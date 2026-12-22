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

 final class Timing {volatile long first=-1,last=-1,ended=-1;volatile String why="none";volatile int frames=0;}
 void measured(final Timing t)throws Exception{
  try(Socket s=socket()){
   s.setSoTimeout(4500); OutputStream o=s.getOutputStream();InputStream i=new BufferedInputStream(s.getInputStream(),8192);
   o.write(("GET /qa-tcp-frames HTTP/1.1\r\nHost: "+host+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));o.flush();
   req(line(i).startsWith("HTTP/1.1 200 "),"bad stream status");String l;boolean id=false;while(!(l=line(i)).isEmpty())id|=l.equalsIgnoreCase("X-Test-Peer: numbered-v1");req(id,"wrong continuous endpoint");
   s.setSoTimeout(400);byte[] b=new byte[8192];int used=0;long begin=ms();
   while(ms()-begin<66000){
    int k;try{k=i.read(b,used,b.length-used);}catch(SocketTimeoutException r){continue;}catch(IOException e){t.ended=System.currentTimeMillis();t.why=e.getClass().getSimpleName();return;}
    if(k<0){t.ended=System.currentTimeMillis();t.why="EOF";return;}used+=k;if(used!=b.length)continue;
    int seen=java.nio.ByteBuffer.wrap(b,0,4).getInt();req(seen==t.frames&&b[4]==90&&b[8191]==90,"frame mismatch");t.frames++;t.last=System.currentTimeMillis();if(t.frames==1)t.first=t.last;used=0;
    if(t.frames==7)mark("seed");
   }
  }
 }
 public void onStart(){Bundle z=new Bundle();try{
  dir=getTargetContext().getFilesDir();
  if(mode.equals("off")){boolean ok=false;try(Socket q=socket()){request(q);ok=true;}catch(Exception expected){}req(!ok,"fixture reachable without VPN");z.putString("negative","pass");finish(Activity.RESULT_OK,z);return;}
  req(mode.equals("trace76")&&!f("seed").exists(),"not unique case");ConnectivityManager cm=(ConnectivityManager)getTargetContext().getSystemService(Context.CONNECTIVITY_SERVICE);
  NetworkCapabilities cap=cm.getNetworkCapabilities(cm.getActiveNetwork());req(cap!=null&&cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&android.os.Process.myUid()>=10000,"not ordinary UID over VPN");
  Timing t=new Timing();measured(t);z.putString("metric",String.format(Locale.ROOT,"first=%d last=%d end=%d why=%s frames=%d",t.first,t.last,t.ended,t.why,t.frames));finish(Activity.RESULT_OK,z);
 }catch(Exception e){z.putString("fail",e.getClass().getSimpleName()+":"+e.getMessage());finish(Activity.RESULT_CANCELED,z);}}
}
