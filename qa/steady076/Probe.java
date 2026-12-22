package pro.veor.qa.mobility;
import android.app.Instrumentation;
import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.net.*;
import android.content.Context;
import java.net.*;
import java.io.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
public final class Probe extends Instrumentation {
 String mode; final String host="198.18.0.1"; final int port=34301, len=1048576;
 long now(){return SystemClock.elapsedRealtimeNanos();}
 double ms(long delta){return delta/1000000.0;}
 void req(boolean b,String why)throws IOException{if(!b)throw new IOException(why);}
 public void onCreate(Bundle a){super.onCreate(a);mode=a.getString("mode","");start();}
 String line(InputStream in)throws Exception{ByteArrayOutputStream b=new ByteArrayOutputStream();for(int i=0;i<512;i++){int x=in.read();if(x<0)throw new EOFException();if(x==10)return b.toString("US-ASCII").trim();b.write(x);}throw new IOException("header too long");}
 Socket socket()throws Exception{Socket s=new Socket();s.setSoTimeout(4000);s.connect(new InetSocketAddress(host,port),3000);s.setTcpNoDelay(true);return s;}
 void segment(InputStream in,OutputStream out,ArrayList<Double> gaps)throws Exception{
  out.write(("GET /qa-stream-segment HTTP/1.1\r\nHost: "+host+"\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));out.flush();String stat=line(in);req(stat.startsWith("HTTP/1.1 200 "),"bad response");
  String l;boolean n=false,fixture=false;while(!(l=line(in)).isEmpty()){if(l.equalsIgnoreCase("Content-Length: "+len))n=true;if(l.equalsIgnoreCase("X-Test-Peer: synthetic-076"))fixture=true;}req(n&&fixture,"wrong endpoint or length");
  byte[] b=new byte[32768];long prev=now();for(int total=0;total<len;){int k=in.read(b,0,Math.min(b.length,len-total));if(k<=0)throw new EOFException();req(b[0]==90&&b[k-1]==90,"wrong payload");long ts=now();gaps.add(ms(ts-prev));prev=ts;total+=k;}
 }


 File dir;
 long ms(){return SystemClock.elapsedRealtime();}
 File f(String n){return new File(dir,"ctcp_"+mode+"_"+n);}
 void mark(String n)throws IOException{try(FileOutputStream s=new FileOutputStream(f(n))){s.write(49);}}
 void request(Socket s)throws Exception{segment(s.getInputStream(),s.getOutputStream(),new ArrayList<Double>());}
 static final class Test {
 volatile long t0, idleAge=-1, freshAt=-1, first=-1,last=-1,sw=-1,lo=-1,settled=-1;
 volatile boolean idleOK=false,freshOK=false;
 volatile String idleErr="none",freshErr="none",activeErr="none";
 final ArrayList<Long> ack=new ArrayList<>();
 }
 void active(final Test t)throws Exception{
  try(Socket s=socket()){
   s.setSoTimeout(4500); OutputStream o=s.getOutputStream();InputStream i=new BufferedInputStream(s.getInputStream(),8192);
   o.write(("GET /qa-tcp-frames HTTP/1.1\r\nHost: "+host+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));o.flush();
   req(line(i).startsWith("HTTP/1.1 200 "),"bad stream status");String l;boolean id=false;while(!(l=line(i)).isEmpty())id|=l.equalsIgnoreCase("X-Test-Peer: numbered-v1");req(id,"wrong continuous endpoint");s.setSoTimeout(350);
   byte[] b=new byte[8192];int used=0,seq=0;
   while(ms()-t.t0<69000){int k;
    try{k=i.read(b,used,b.length-used);}catch(SocketTimeoutException r){continue;}
    if(k<0)throw new EOFException();used+=k;if(used!=b.length)continue;
    int seen=java.nio.ByteBuffer.wrap(b,0,4).getInt();req(seen==seq&&b[4]==90&&b[8191]==90,"frame sequence/payload mismatch");
    seq++;used=0;long at=ms()-t.t0;t.ack.add(at);t.last=at;if(seq==1)t.first=at;
    if(seq==7)mark("seed");
   }
  }
 }
 public void onStart(){Bundle z=new Bundle();Socket idle=null;try{
  dir=getTargetContext().getFilesDir();
  if(mode.equals("off")){boolean ok=false;try(Socket q=socket()){request(q);ok=true;}catch(Exception expected){}req(!ok,"fixture reachable without VPN");z.putString("negative","pass");finish(Activity.RESULT_OK,z);return;}
  req(mode.matches("v(75|76)_(steady|switch)")&&!f("seed").exists(),"not unique case");ConnectivityManager cm=(ConnectivityManager)getTargetContext().getSystemService(Context.CONNECTIVITY_SERVICE);
  NetworkCapabilities cap=cm.getNetworkCapabilities(cm.getActiveNetwork());req(cap!=null&&cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&android.os.Process.myUid()>=10000,"not ordinary UID over VPN");
  idle=socket();request(idle);
  final Socket idleSock=idle;Test t=new Test();t.t0=ms();
  Thread flow=new Thread(()->{try{active(t);}catch(Exception e){t.activeErr=e.getClass().getSimpleName();}});flow.setDaemon(true);flow.start();
  Thread warm=new Thread(()->{while(ms()-t.t0<62000)SystemClock.sleep(30);t.idleAge=ms()-t.t0;try{request(idleSock);t.idleOK=true;}catch(Exception e){t.idleErr=e.getClass().getSimpleName();}});warm.setDaemon(true);warm.start();
  Thread fresh=new Thread(()->{while(!f("loss").isFile()&&ms()-t.t0<56000)SystemClock.sleep(30);
   if(!f("loss").isFile())return;
   t.freshAt=ms()-t.t0;try(Socket s=socket()){request(s);t.freshOK=true;}catch(Exception e){t.freshErr=e.getClass().getSimpleName();}
  });fresh.setDaemon(true);fresh.start();
  while(ms()-t.t0<70000){long age=ms()-t.t0;
   if(t.sw<0&&f("trigger").isFile())t.sw=age;if(t.settled<0&&f("new").isFile())t.settled=age;if(t.lo<0&&f("loss").isFile())t.lo=age;
   SystemClock.sleep(30);}
  flow.join(6000);warm.join(3000);fresh.join(3000);
  req(!flow.isAlive()&&!warm.isAlive()&&!fresh.isAlive()&&t.first>=0&&t.sw>t.first&&t.settled>=t.sw&&t.lo>t.settled&&t.lo<51000&&t.idleAge>=62000&&t.idleAge<63000,"timing/flow control incomplete");
  long[] bins=new long[4];long prev=-1,gap=0;for(long at:t.ack){bins[at<t.sw?0:at<t.settled?1:at<t.lo?2:3]++;if(prev>=0)gap=Math.max(gap,at-prev);prev=at;}
  long gapSwitch=-1,gapLoss=-1,atSw=-1,atLo=-1;
  for(long at:t.ack){if(at<=t.sw)atSw=at;else if(gapSwitch<0&&atSw>=0)gapSwitch=at-atSw;if(at<=t.lo)atLo=at;else if(gapLoss<0&&atLo>=0)gapLoss=at-atLo;}
  long tail=Math.max(0,69000-t.last);
  z.putString("metric",String.format(Locale.ROOT,"frames=%d,%d,%d,%d first_ms=%d last_ms=%d switch_ms=%d settled_ms=%d loss_ms=%d max_completed_gap_ms=%d tail_ms=%d max_observed_pause_ms=%d across_switch_ms=%d across_loss_ms=%d active_err=%s idle_age_ms=%d idle_ok=%s idle_err=%s fresh_ok=%s fresh_at_ms=%d fresh_err=%s",bins[0],bins[1],bins[2],bins[3],t.first,t.last,t.sw,t.settled,t.lo,gap,tail,Math.max(gap,tail),gapSwitch,gapLoss,t.activeErr,t.idleAge,t.idleOK,t.idleErr,t.freshOK,t.freshAt,t.freshErr));
  finish(Activity.RESULT_OK,z);
 }catch(Exception e){z.putString("fail",e.getClass().getSimpleName()+":"+e.getMessage());finish(Activity.RESULT_CANCELED,z);}finally{if(idle!=null)try{idle.close();}catch(IOException ignored){}}}
}
