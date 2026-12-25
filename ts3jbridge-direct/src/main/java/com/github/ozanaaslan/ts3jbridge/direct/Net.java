package com.github.ozanaaslan.ts3jbridge.direct;

import computer.iroh.Accepting;
import computer.iroh.BiStream;
import computer.iroh.Connection;
import computer.iroh.Endpoint;
import computer.iroh.EndpointAddr;
import computer.iroh.EndpointOptions;
import computer.iroh.EndpointTicket;
import computer.iroh.Incoming;
import computer.iroh.Iroh_ffiKt;
import computer.iroh.RecvStream;
import computer.iroh.SendStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;

/**
 * This computer's end of the direct connections, with iroh. Its key is new every time, so nobody can recognize the
 * user by it. As soon as it exists, it asks iroh's public servers for its own address.
 */
final class Net implements AutoCloseable {

    private static final byte[] PROTOCOL = "ts3jbridge/direct/1".getBytes(StandardCharsets.UTF_8);
    private static final Method READ = method("readExact-"); // Java cannot write these names
    private static final Method SOME = method("read-");

    private final Endpoint endpoint;
    private final boolean servers;

    /** One connection: messages in both directions. Reading and writing block, each on one thread. */
    static final class Pipe implements AutoCloseable {
        private final Connection connection;
        private final SendStream out;
        private final RecvStream in;

        Pipe(Connection connection, BiStream stream) {
            this.connection = connection;
            this.out = stream.send();
            this.in = stream.recv();
        }

        void write(byte[] data) throws IOException {
            byte[] all = ByteBuffer.allocate(4 + data.length).putInt(data.length).put(data).array();
            Net.<Object>run(k -> out.writeAll(all, k));
        }

        byte[] read(int most) throws IOException {
            int n = ByteBuffer.wrap(exactly(4)).getInt();
            if (n < 0 || n > most) {
                throw new IOException("Message of " + n + " bytes");
            }
            return n == 0 ? new byte[0] : exactly(n);
        }

        /** Without a promise that it arrives, or when. */
        void send(byte[] small) throws IOException {
            try {
                connection.sendDatagram(small);
            } catch (Exception e) {
                throw new IOException(e.toString(), e);
            }
        }

        byte[] receive() throws IOException {
            return Net.<byte[]>run(k -> connection.readDatagram(k));
        }

        private byte[] exactly(int n) throws IOException {
            return Net.<byte[]>run(k -> {
                try {
                    return READ.invoke(in, n, k);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        }

        @Override
        public void close() {
            try {
                connection.close(0L, new byte[0]);
            } catch (Exception | LinkageError e) {
                // it was closed already
            }
        }
    }

    interface Call<T> {
        Object start(Continuation<? super T> k) throws Throwable;
    }

    /** @param servers false for tests: only addresses of this computer */
    Net(boolean servers) throws IOException {
        this.servers = servers;
        EndpointOptions options = new EndpointOptions();
        options.setPreset(servers ? Iroh_ffiKt.presetN0() : Iroh_ffiKt.presetMinimal());
        options.setAlpns(List.of(PROTOCOL));
        endpoint = run(k -> Endpoint.Companion.bind(options, k));
    }

    /** How others reach this computer; contains its IP addresses. Waits a moment for the servers. */
    String ticket() throws IOException {
        if (servers) {
            Thread wait = daemon("direct-online", () -> {
                try {
                    Net.<Object>run(k -> endpoint.online(k));
                } catch (IOException e) {
                    // then only with the local addresses
                }
            });
            try {
                wait.join(TimeUnit.SECONDS.toMillis(6));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            wait.interrupt();
        }
        try {
            return EndpointTicket.Companion.fromAddr(endpoint.addr()).toString();
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    Pipe dial(String ticket) throws IOException {
        EndpointAddr to;
        try {
            to = EndpointTicket.Companion.fromString(ticket).endpointAddr();
        } catch (Exception e) {
            throw new IOException("Not an address", e);
        }
        Connection c = run(k -> endpoint.connect(to, PROTOCOL, k));
        return new Pipe(c, Net.<BiStream>run(k -> c.openBi(k)));
    }

    Connection connect(EndpointAddr to, byte[] protocol) throws IOException {
        return run(k -> endpoint.connect(to, protocol, k));
    }

    /** What is there, or empty at the end. */
    static byte[] read(RecvStream in, int most) throws IOException {
        return Net.<byte[]>run(k -> {
            try {
                return SOME.invoke(in, most, k);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    /** Calls the handler on a new thread for each connection. The stream only arrives with the other side's first message. */
    void accept(Consumer<Pipe> handler) {
        daemon("direct-accept", () -> {
            while (!endpoint.isClosed()) {
                try {
                    Incoming next = run(k -> endpoint.acceptNext(k));
                    if (next == null) {
                        return;
                    }
                    daemon("direct-incoming", () -> {
                        try {
                            Accepting a = run(k -> next.accept(k));
                            Connection c = run(k -> a.connect(k));
                            Thread limit = daemon("direct-limit", () -> {
                                try {
                                    Thread.sleep(10_000);
                                    c.close(1L, new byte[0]);
                                } catch (Exception e) {
                                    // it said who it is in time
                                }
                            });
                            BiStream s = run(k -> c.acceptBi(k));
                            limit.interrupt();
                            handler.accept(new Pipe(c, s));
                        } catch (IOException e) {
                            // whoever that was is gone
                        }
                    });
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    static Thread daemon(String name, Runnable what) {
        Thread t = new Thread(what, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    @SuppressWarnings("unchecked")
    static <T> T run(Call<T> call) throws IOException {
        try {
            return (T) BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, k) -> {
                try {
                    return call.start((Continuation<? super T>) (Continuation<?>) k);
                } catch (Throwable e) {
                    throw Net.<RuntimeException>unchecked(e);
                }
            });
        } catch (Throwable e) {
            if (e instanceof Error error) {
                throw error;
            }
            throw new IOException(e.toString(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> X unchecked(Throwable e) throws X {
        throw (X) e;
    }

    private static Method method(String start) {
        for (Method m : RecvStream.class.getMethods()) {
            if (m.getName().startsWith(start)) {
                return m;
            }
        }
        throw new NoSuchMethodError(start);
    }

    @Override
    public void close() {
        try {
            Net.<Object>run(k -> endpoint.shutdown(k));
        } catch (IOException e) {
            // closed anyway
        }
    }
}
