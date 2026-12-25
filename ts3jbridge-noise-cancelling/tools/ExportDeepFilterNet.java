import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Makes weights.bin for DeepFilterNetwork.java out of the original model (models/DeepFilterNet3_onnx.tar.gz
 * of github.com/Rikorose/DeepFilterNet, unpacked):
 * java ExportDeepFilterNet.java folder-with-onnx-files weights.bin
 * The values follow each other as 16 bit floats, already turned the way the Java code reads them.
 */
public class ExportDeepFilterNet {
  static final List<float[]> all = new ArrayList<>();
  static Onnx m;

  static Onnx.T one(String node, int input) {
    for (Onnx.N n : m.nodes) if (n.name.equals(node) || n.out.get(0).equals(node + "_output_0")) return m.value(n.in.get(input));
    throw new RuntimeException(node);
  }
  static void plain(Onnx.T t) { all.add(t.f); }
  /** Matrix [a][b] to [b][a]. */
  static void turned(Onnx.T t, int a, int b) { float[] o = new float[a * b]; for (int i = 0; i < a; i++) for (int j = 0; j < b; j++) o[j * a + i] = t.f[i * b + j]; all.add(o); }
  static void separable(String name, String deep, String mix) { turned(one(deep, 1), 64, 3); turned(one(mix, 1), 64, 64); plain(one(mix, 2)); }
  static void gru(String node) { turned(one(node, 1), 768, 256); turned(one(node, 2), 768, 256); plain(one(node, 3)); }

  public static void main(String[] a) throws Exception {
    m = Onnx.read(a[0] + "/enc.onnx");
    turned(one("/erb_conv0/1/Conv", 1), 64, 9); plain(one("/erb_conv0/1/Conv", 2));
    separable("erb1", "/erb_conv1/0/Conv", "/erb_conv1/1/Conv");
    separable("erb2", "/erb_conv2/Conv", "/erb_conv2/Conv_1");
    separable("erb3", "/erb_conv3/0/Conv", "/erb_conv3/1/Conv");
    turned(one("/df_conv0/1/Conv", 1), 64, 9); turned(one("/df_conv0/2/Conv", 1), 64, 64); plain(one("/df_conv0/2/Conv", 2));
    separable("fine1", "/df_conv1/Conv", "/df_conv1/Conv_1");
    plain(one("/df_fc_emb/0/Einsum", 1)); plain(one("/emb_gru/linear_in/0/Einsum", 1));
    gru("/emb_gru/GRU"); plain(one("/emb_gru/linear_out/0/Einsum", 1));
    plain(one("/lsnr_fc/0/MatMul", 1)); plain(one("/lsnr_fc/0/Add", 0));
    m = Onnx.read(a[0] + "/erb_dec.onnx");
    plain(one("/emb_gru/linear_in/Einsum", 1)); gru("/emb_gru/GRU"); gru("/emb_gru/GRU_1"); plain(one("/emb_gru/linear_out/Einsum", 1));
    for (String p : new String[] {"/conv3p/0/Conv", "/conv2p/Conv", "/conv1p/Conv", "/conv0p/Conv"}) { plain(one(p, 1)); plain(one(p, 2)); }
    separable("up3", "/convt3/Conv", "/convt3/Conv_1");
    separable("up2", "/convt2/0/ConvTranspose", "/convt2/1/Conv");
    separable("up1", "/convt1/ConvTranspose", "/convt1/Conv");
    turned(one("/conv0_out/0/Conv", 1), 64, 3); plain(one("/conv0_out/0/Conv", 2));
    m = Onnx.read(a[0] + "/df_dec.onnx");
    plain(one("/df_gru/linear_in/linear_in.0/Einsum", 1)); gru("/df_gru/gru/GRU"); gru("/df_gru/gru/GRU_1");
    plain(one("/df_skip/Einsum", 1)); plain(one("/df_out/df_out.0/Einsum", 1));
    plain(one("/df_convp/df_convp.1/Conv", 1)); plain(one("/df_convp/df_convp.2/Conv", 1)); plain(one("/df_convp/df_convp.2/Conv", 2));
    int n = 0; for (float[] f : all) n += f.length;
    ByteBuffer out = ByteBuffer.allocate(2 * n).order(ByteOrder.LITTLE_ENDIAN);
    for (float[] f : all) for (float x : f) out.putShort(Float.floatToFloat16(x));
    Files.write(Path.of(a[1]), out.array());
    System.out.println(n + " values");
  }
}

/** Minimal reader for ONNX files. */
class Onnx {
  static class T { String name=""; long[] dims={}; int type; float[] f; long[] l; public String toString(){ String v= f!=null&&f.length<=8?Arrays.toString(f): l!=null&&l.length<=12?Arrays.toString(l):""; return "t"+type+Arrays.toString(dims)+v; } }
  static class N { String op="",name=""; List<String> in=new ArrayList<>(),out=new ArrayList<>(); Map<String,Object> at=new LinkedHashMap<>(); }
  List<N> nodes=new ArrayList<>(); Map<String,T> init=new LinkedHashMap<>(); List<String> ins=new ArrayList<>(),outs=new ArrayList<>();
  interface F { void f(int no,long v,ByteBuffer b); }
  static long vi(ByteBuffer b){ long r=0; int s=0; while(true){ byte x=b.get(); r|=(long)(x&127)<<s; if(x>=0)return r; s+=7; } }
  static void msg(ByteBuffer b,F f){ while(b.hasRemaining()){ int k=(int)vi(b); switch(k&7){ case 0->f.f(k>>>3,vi(b),null); case 1->f.f(k>>>3,b.getLong(),null); case 5->f.f(k>>>3,b.getInt()&0xffffffffL,null); case 2->{ int n=(int)vi(b); ByteBuffer c=b.slice(b.position(),n).order(ByteOrder.LITTLE_ENDIAN); b.position(b.position()+n); f.f(k>>>3,0,c);} default->throw new RuntimeException("wire"); } } }
  static String str(ByteBuffer b){ byte[] x=new byte[b.remaining()]; b.get(x); return new String(x,StandardCharsets.UTF_8); }
  static T tensor(ByteBuffer b){ T t=new T(); List<Long> d=new ArrayList<>(),l=new ArrayList<>(); List<Float> fl=new ArrayList<>(); ByteBuffer[] raw=new ByteBuffer[1];
    msg(b,(n,v,c)->{ switch(n){ case 1->{ if(c==null)d.add(v); else while(c.hasRemaining())d.add(vi(c)); } case 2->t.type=(int)v; case 4->{ if(c==null)fl.add(Float.intBitsToFloat((int)v)); else while(c.hasRemaining())fl.add(c.getFloat()); } case 5,7->{ if(c==null)l.add(v); else while(c.hasRemaining())l.add(vi(c)); } case 8->t.name=str(c); case 9->raw[0]=c; default->{} } });
    t.dims=d.stream().mapToLong(x->x).toArray();
    if(raw[0]!=null){ ByteBuffer r=raw[0]; if(t.type==1){ t.f=new float[r.remaining()/4]; r.asFloatBuffer().get(t.f);} else if(t.type==7){ t.l=new long[r.remaining()/8]; r.asLongBuffer().get(t.l);} else if(t.type==9){ t.l=new long[r.remaining()]; for(int i=0;i<t.l.length;i++)t.l[i]=r.get(i);} else if(t.type==6){ t.l=new long[r.remaining()/4]; for(int i=0;i<t.l.length;i++)t.l[i]=r.getInt(i*4);} else throw new RuntimeException("type "+t.type); }
    else if(!fl.isEmpty()){ t.f=new float[fl.size()]; for(int i=0;i<t.f.length;i++)t.f[i]=fl.get(i);} else t.l=l.stream().mapToLong(x->x).toArray();
    return t; }
  static Onnx read(String file) throws Exception { Onnx g=new Onnx(); ByteBuffer b=ByteBuffer.wrap(Files.readAllBytes(Path.of(file))).order(ByteOrder.LITTLE_ENDIAN);
    msg(b,(n,v,c)->{ if(n==7) msg(c,(m,w,e)->{ switch(m){ case 1->g.nodes.add(node(e)); case 5->{ T t=tensor(e); g.init.put(t.name,t);} case 11->g.ins.add(info(e)); case 12->g.outs.add(info(e)); default->{} } }); }); return g; }
  static String info(ByteBuffer b){ StringBuilder s=new StringBuilder(); msg(b,(n,v,c)->{ if(n==1)s.append(str(c)); if(n==2)msg(c,(a,x,d)->{ if(a==1)msg(d,(p,y,e)->{ if(p==2)msg(e,(q,z,h)->{ if(q==1)msg(h,(r,u,i)->s.append(" ").append(r==1?""+u:i==null?"?":str(i))); }); }); }); }); return s.toString(); }
  static N node(ByteBuffer b){ N x=new N(); msg(b,(n,v,c)->{ switch(n){ case 1->x.in.add(str(c)); case 2->x.out.add(str(c)); case 3->x.name=str(c); case 4->x.op=str(c); case 5->{ String[] nm=new String[1]; List<Object> val=new ArrayList<>(); List<Long> li=new ArrayList<>(); msg(c,(m,w,e)->{ switch(m){ case 1->nm[0]=str(e); case 2->val.add(Float.intBitsToFloat((int)w)); case 3->val.add(w); case 4->val.add(str(e)); case 5->val.add(tensor(e)); case 8->{ if(e==null)li.add(w); else while(e.hasRemaining())li.add(vi(e)); } default->{} } }); x.at.put(nm[0],!li.isEmpty()?li:val.isEmpty()?li:val.get(0)); } default->{} } }); return x; }
  /** A weight, or the content of a Constant node. */
  T value(String name) { T t = init.get(name); if (t != null) return t; for (N n : nodes) if (n.op.equals("Constant") && n.out.get(0).equals(name)) return (T) n.at.get("value"); throw new RuntimeException(name); }
}
