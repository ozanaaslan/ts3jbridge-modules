package com.github.ozanaaslan.ts3jbridge.direct;

import computer.iroh.BiStream;
import computer.iroh.Connection;
import computer.iroh.EndpointAddr;
import computer.iroh.EndpointId;
import computer.iroh.EndpointTicket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.Arrays;

/**
 * A port on this computer that leads to a program somewhere else, which is reached by its ID with iroh: no open port at a
 * router is needed there. TCP and, on the same port, UDP. Connects when it is used, and again after an interruption.
 * Other programs of this computer can use the port too, so what is behind it has to know its people itself.
 */
public final class Tunnel implements AutoCloseable {

    private static final int PIECE = 1 << 16;

    private final Net net;
    private final byte[] protocol;
    private final EndpointAddr to;
    private final ServerSocket tcp;
    private final DatagramSocket udp;
    private volatile SocketAddress asks; // who sent UDP here last
    private Connection connection;

    private Tunnel(String protocol, EndpointAddr to, boolean servers) throws IOException {
        this.protocol = protocol.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        this.to = to;
        ServerSocket stream = null;
        DatagramSocket packets = null;
        for (int i = 0; packets == null; i++) { // the same number has to be free for both
            stream = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            try {
                packets = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), stream.getLocalPort()));
            } catch (IOException e) {
                stream.close();
                if (i == 20) {
                    throw e;
                }
            }
        }
        tcp = stream;
        udp = packets;
        try {
            net = new Net(servers);
        } catch (IOException | RuntimeException | Error e) {
            tcp.close();
            udp.close();
            throw e;
        }
        Net.daemon("tunnel-accept", this::accept);
        Net.daemon("tunnel-udp", this::packets);
    }

    /** @param id 32 bytes, the public key of the other side */
    public static Tunnel open(String protocol, byte[] id) throws IOException {
        try {
            return new Tunnel(protocol, new EndpointAddr(EndpointId.Companion.fromBytes(id), null, java.util.List.of()), true);
        } catch (computer.iroh.IrohException e) {
            throw new IOException("Not an ID", e);
        }
    }

    /** For tests, without any server: the ticket has the addresses in it. */
    public static Tunnel local(String protocol, String ticket) throws IOException {
        try {
            return new Tunnel(protocol, EndpointTicket.Companion.fromString(ticket).endpointAddr(), false);
        } catch (computer.iroh.IrohException e) {
            throw new IOException("Not an address", e);
        }
    }

    /** On 127.0.0.1. */
    public int port() {
        return tcp.getLocalPort();
    }

    private synchronized Connection connection() throws IOException {
        if (connection == null || connection.closeReason() != null) {
            Connection c = net.connect(to, protocol);
            connection = c;
            Net.daemon("tunnel-answers", () -> answers(c));
        }
        return connection;
    }

    private void accept() {
        while (!tcp.isClosed()) {
            try {
                Socket s = tcp.accept();
                Net.daemon("tunnel", () -> {
                    try {
                        Connection c = connection();
                        pass(s, Net.<BiStream>run(k -> c.openBi(k)));
                    } catch (IOException e) {
                        shut(s); // the program that asked sees that nobody is there
                    }
                });
            } catch (IOException e) {
                // closed, or one of them has given up already
            }
        }
    }

    /** Both directions, until both are over. */
    private static void pass(Socket s, BiStream far) {
        Thread there = Net.daemon("tunnel-out", () -> {
            try {
                InputStream in = s.getInputStream();
                byte[] some = new byte[PIECE];
                for (int n = in.read(some); n >= 0; n = in.read(some)) {
                    byte[] piece = Arrays.copyOf(some, n);
                    Net.<Object>run(k -> far.send().writeAll(piece, k));
                }
                Net.<Object>run(k -> far.send().finish(k));
            } catch (IOException e) {
                shut(s);
            }
        });
        try {
            OutputStream out = s.getOutputStream();
            for (byte[] piece = Net.read(far.recv(), PIECE); piece.length > 0; piece = Net.read(far.recv(), PIECE)) {
                out.write(piece);
            }
            s.shutdownOutput();
            there.join();
        } catch (IOException | InterruptedException e) {
            // broken off
        }
        shut(s);
    }

    private static void shut(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // it is
        }
    }

    private void packets() {
        byte[] space = new byte[2048];
        while (!udp.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(space, space.length);
                udp.receive(p);
                asks = p.getSocketAddress();
                Connection c;
                synchronized (this) {
                    c = connection;
                }
                if (c != null) { // TCP goes first
                    c.sendDatagram(Arrays.copyOf(space, p.getLength()));
                }
            } catch (Exception e) {
                // lost, as packets may be
            }
        }
    }

    private void answers(Connection c) {
        try {
            while (true) {
                byte[] packet = Net.<byte[]>run(k -> c.readDatagram(k));
                SocketAddress who = asks;
                if (who != null) {
                    try {
                        udp.send(new DatagramPacket(packet, packet.length, who));
                    } catch (IOException e) {
                        if (udp.isClosed()) {
                            return;
                        }
                    }
                }
            }
        } catch (IOException e) {
            // this connection is over
        }
    }

    @Override
    public void close() {
        shutPorts();
        net.close();
    }

    private void shutPorts() {
        udp.close();
        try {
            tcp.close();
        } catch (IOException e) {
            // it is
        }
    }
}
