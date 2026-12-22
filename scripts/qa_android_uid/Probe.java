package pro.veor.qa.mobility;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.net.*;
import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
public final class Probe extends Instrumentation {
 static final int MB=1048576; String tok; boolean bind; Network vpn; ConnectivityManager cm; File dir; final long beg=SystemClock.elapsedRealtime();
 final List<String> events=Collections.synchronizedList(new ArrayList<String>());
 final AtomicBoolean stop=new AtomicBoolean(); volatile int acks,post,seq; volatile long gap,last,firstAfter=-1,go=-1;volatile int atGate=Integer.MAX_VALUE;
 public void onCreate(Bundle args){super.onCreate(args);tok=args.getString("token","");bind="yes".equals(args.getString("bind"));start();}
 void req(boolean x,String m)throws IOException{if(!x)throw new IOException(m);}
 String caps(Network n,NetworkCapabilities c){return n==null||c==null?"none":n.toString()+":"+(c.hasTransport(4)?"vpn,":"")+(c.hasTransport(1)?"wifi,":"")+(c.hasTransport(0)?"cell,":"");}
 void evt(String kind,Network n,NetworkCapabilities c){synchronized(events){if(events.size()<25)events.add((SystemClock.elapsedRealtime()-beg)+":"+kind+":"+caps(n,c));}}
 void flag(String n)throws IOException{new File(dir,n+tok).createNewFile();}
 Socket sock()throws Exception{Socket s=bind?vpn.getSocketFactory().createSocket():new Socket();s.setSoTimeout(30000);s.connect(new InetSocketAddress("198.18.0.1",34301),6000);return s;}
 static byte[] read(InputStream is,int n)throws IOException{byte[] b=new byte[n];new DataInputStream(is).readFully(b);return b;}
 static void head(InputStream s)throws Exception{ByteArrayOutputStream o=new ByteArrayOutputStream();int a=0,v;while((v=s.read())>=0){o.write(v);a=(a<<8)|v;if(a==0x0d0a0d0a)break;if(o.size()>=4096)throw new IOException("header_limit");}if(!o.toString("US-ASCII").matches("(?s)HTTP/1[.][01] 200 .*"))throw new IOException("no_200");}
 String transfer(boolean upload){
  int done=0;try(Socket s=sock()){InputStream in=s.getInputStream();OutputStream out=s.getOutputStream();
   String hdr=(upload?"POST /HandoverUpload":"GET /HandoverDownload")+" HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nX-Handover: "+tok+"\r\nConnection: close\r\n"+(upload?"Content-Length: 1048576\r\n":"")+"\r\n";
   out.write(hdr.getBytes(StandardCharsets.US_ASCII));out.flush();
   if(upload){
    byte[] b=new byte[16384];MessageDigest md=MessageDigest.getInstance("SHA-256");
    for(int k=0;k<64;k++){Arrays.fill(b,(byte)(k^91));if(k==48){long end=SystemClock.elapsedRealtime()+50000;while(!new File(dir,"go"+tok).isFile()){req(SystemClock.elapsedRealtime()<end,"no_gate");Thread.sleep(40);}}
      out.write(b);out.flush();md.update(b);done+=b.length;if(k<48)Thread.sleep(130);}
    head(in);req(Arrays.equals(read(in,32),md.digest()),"hash");}
   else{head(in);byte[] b=new byte[8192];for(;;){int n=in.read(b);if(n<0)break;for(int i=0;i<n;i++)req(b[i]==(byte)((done+i)/16384),"bytes");done+=n;if(done>=4096)flag("down");}req(done==MB,"truncated");}
   return "ok:"+done;
  }catch(Exception e){return "failed:"+e.getClass().getSimpleName()+":"+done;}
 }
 String freshHttp(){
  try(Socket s=sock()){s.setSoTimeout(3500);s.getOutputStream().write("GET /Handover HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
   String v=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.US_ASCII)).readLine();return v!=null&&v.matches("HTTP/1[.][01] 204( .*)?")?"ok":"failed_code";
  }catch(Exception e){return "failed_"+e.getClass().getSimpleName();}}
 String freshUdp(){long t0=SystemClock.elapsedRealtime();
  try(DatagramSocket s=new DatagramSocket(null)){if(bind)vpn.bindSocket(s);s.connect(InetAddress.getByName("198.18.0.1"),34306);s.setSoTimeout(100);byte[] b=new byte[120],r=new byte[180];
   new SecureRandom().nextBytes(b);System.arraycopy("PH-AUD1!".getBytes(StandardCharsets.US_ASCII),0,b,0,8);DatagramPacket out=new DatagramPacket(b,b.length),answer=new DatagramPacket(r,r.length);
   for(int i=1;SystemClock.elapsedRealtime()-t0<5000;i++){ByteBuffer.wrap(b).putInt(16,i);s.send(out);try{answer.setLength(r.length);s.receive(answer);if(answer.getLength()==b.length&&Arrays.equals(b,Arrays.copyOf(r,b.length)))return "ok:"+(SystemClock.elapsedRealtime()-t0);}catch(SocketTimeoutException ignored){}}
   return "no_fresh_echo";}catch(Exception e){return "failed_"+e.getClass().getSimpleName();}}
 void audio(){
  try(DatagramSocket s=new DatagramSocket(null)){if(bind)vpn.bindSocket(s);s.connect(InetAddress.getByName("198.18.0.1"),34306);s.setSoTimeout(25);
   long nonce=new SecureRandom().nextLong();byte[] b=new byte[120],r=new byte[180];new SecureRandom().nextBytes(b);System.arraycopy("PH-AUD1!".getBytes(StandardCharsets.US_ASCII),0,b,0,8);ByteBuffer.wrap(b).putLong(8,nonce);
   DatagramPacket packet=new DatagramPacket(b,b.length),answer=new DatagramPacket(r,r.length);
   for(int i=1;!stop.get();i++){long at=SystemClock.elapsedRealtime();ByteBuffer.wrap(b).putInt(16,i);seq=i;
    try{s.send(packet);answer.setLength(r.length);s.receive(answer);int k=ByteBuffer.wrap(r).getInt(16);
     if(answer.getLength()==b.length&&ByteBuffer.wrap(r).getLong(8)==nonce&&k>0&&i-k<12&&i>=k){
      boolean ok=true;for(int j=20;j<b.length;j++)ok&=r[j]==b[j];if(ok){long n=SystemClock.elapsedRealtime();if(last>0)gap=Math.max(gap,n-last);last=n;acks++;if(acks==3)flag("udp");if(go>=0&&k>atGate){post++;if(firstAfter<0)firstAfter=n-go;}}}
    }catch(IOException ignored){}
    long wait=40-(SystemClock.elapsedRealtime()-at);if(wait>0)Thread.sleep(wait);}
  }catch(Exception ignored){}
 }
 public void onStart(){
  Bundle res=new Bundle();ExecutorService pool=Executors.newFixedThreadPool(5);
  ConnectivityManager.NetworkCallback cb=new ConnectivityManager.NetworkCallback(){public void onAvailable(Network n){evt("available",n,cm.getNetworkCapabilities(n));}public void onCapabilitiesChanged(Network n,NetworkCapabilities c){evt("caps",n,c);}public void onLost(Network n){evt("lost",n,null);}};
  try{Context ctx=getTargetContext();dir=ctx.getFilesDir();cm=(ConnectivityManager)ctx.getSystemService(Context.CONNECTIVITY_SERVICE);vpn=cm.getActiveNetwork();NetworkCapabilities before=cm.getNetworkCapabilities(vpn);req(Process.myUid()>=10000&&tok.matches("[a-f0-9]{32}")&&before!=null&&before.hasTransport(NetworkCapabilities.TRANSPORT_VPN),"not_regular_app_on_vpn");
   res.putString("identity","ordinary_uid:"+Process.myUid()+" mode:"+(bind?"explicit_vpn":"ordinary_default")+" net:"+caps(vpn,before));cm.registerDefaultNetworkCallback(cb);
   Future<String> down=pool.submit(()->transfer(false)),up=pool.submit(()->transfer(true));pool.submit(()->{audio();return true;});
   long t=SystemClock.elapsedRealtime()+60000;while(!new File(dir,"go"+tok).isFile()){req(SystemClock.elapsedRealtime()<t,"no_transition");Thread.sleep(25);}
   atGate=seq;go=SystemClock.elapsedRealtime();Future<String> http=pool.submit(()->freshHttp()),udp2=pool.submit(()->freshUdp());String downResult=down.get(33,TimeUnit.SECONDS),upResult=up.get(33,TimeUnit.SECONDS);for(int i=0;i<80&&post<5;i++)Thread.sleep(100);String hc=http.get(12,TimeUnit.SECONDS),uc=udp2.get(8,TimeUnit.SECONDS);res.putString("fresh","http="+hc+" udp="+uc);
   res.putString("streams","download="+downResult+" upload="+upResult);res.putString("udp","ack="+acks+" post="+post+" gap_ms="+gap+" first_after_gate_ms="+firstAfter);
   res.putString("events",events.toString());res.putString("end",caps(cm.getActiveNetwork(),cm.getNetworkCapabilities(cm.getActiveNetwork())));
   res.putString("pass",String.valueOf(downResult.equals("ok:"+MB)&&upResult.equals("ok:"+MB)&&post>=5&&hc.equals("ok")&&uc.startsWith("ok:")));
  }catch(Exception e){res.putString("error",e.getClass().getSimpleName()+":"+e.getMessage());}finally{stop.set(true);pool.shutdownNow();try{cm.unregisterNetworkCallback(cb);}catch(Exception ignored){}finish(0,res);}
 }
}
