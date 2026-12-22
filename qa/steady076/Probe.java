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

 final java.security.SecureRandom rng=new java.security.SecureRandom();
 File dir;
 long ms(){return SystemClock.elapsedRealtime();}
 File f(String n){return new File(dir,"late_"+n);}
 void mark(String n)throws IOException{try(FileOutputStream s=new FileOutputStream(f(n))){s.write(49);}}
 byte[] payload(long nonce,int seq){byte[] b=new byte[80];System.arraycopy("PH-AUD1!".getBytes(StandardCharsets.US_ASCII),0,b,0,8);java.nio.ByteBuffer.wrap(b).putLong(8,nonce).putInt(16,seq);return b;}
 DatagramSocket ds()throws Exception{DatagramSocket s=new DatagramSocket();s.connect(InetAddress.getByName(host),34306);s.setSoTimeout(90);return s;}
 boolean hit(DatagramSocket s,long nonce,int seq)throws Exception{byte[] b=payload(nonce,seq),r=new byte[180];s.send(new DatagramPacket(b,b.length));long until=ms()+90;while(ms()<until){s.setSoTimeout((int)Math.max(1,until-ms()));DatagramPacket a=new DatagramPacket(r,r.length);try{s.receive(a);}catch(SocketTimeoutException e){return false;}if(a.getLength()==b.length && Arrays.equals(b,Arrays.copyOf(r,b.length)))return true;}return false;}
 static final class Controls {volatile int freshRx=0,freshTx=0;volatile boolean freshHttp=false,persistAfter=false;volatile String err="none";}
 void request(Socket s)throws Exception{segment(s.getInputStream(),s.getOutputStream(),new ArrayList<Double>());}
 public void onStart(){Bundle z=new Bundle();Socket keep=null;
 try{dir=getTargetContext().getFilesDir();ConnectivityManager cm=(ConnectivityManager)getTargetContext().getSystemService(Context.CONNECTIVITY_SERVICE);
 if(mode.equals("off")){boolean http=false,udp=false;try(Socket q=socket()){request(q);http=true;}catch(Exception expected){}try(DatagramSocket w=ds()){udp=hit(w,rng.nextLong(),1);}catch(Exception expected){}req(!http&&!udp,"fixture reachable without VPN");z.putString("negative","pass");finish(Activity.RESULT_OK,z);return;}
 Network v=cm.getActiveNetwork();NetworkCapabilities cap=cm.getNetworkCapabilities(v);req(cap!=null&&cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&android.os.Process.myUid()>=10000,"not ordinary UID over VPN");
 req(mode.equals("retained")&&!f("seed").exists(),"not fresh fixture");
 keep=socket();request(keep);final Socket keepSock=keep;final Controls c=new Controls();
 int[] tx=new int[5],rx=new int[5];long last=0,maxGap=0,postFirst=-1,preSince=0,lostAt=0;boolean freshStarted=false;
 long start=ms();int seq=0,local=-1,localEnd=-2;Thread worker=null;
 try(DatagramSocket w=ds()){local=w.getLocalPort();long nonce=rng.nextLong();
  while(ms()-start<140000){
   long n=ms();boolean overlap=f("overlap").isFile(),pre=f("pre").isFile(),loss=f("lost").isFile();
   if(pre&&preSince==0)preSince=n;
   if(loss&&lostAt==0)lostAt=n;
   int slot=loss?(n-lostAt<5000?3:4):pre?2:overlap?1:0;
   if(loss&&!freshStarted){freshStarted=true;worker=new Thread(()->{
    try(DatagramSocket t=ds()){long nn=rng.nextLong();for(int k=1;k<=15;k++){c.freshTx++;try{if(hit(t,nn,k))c.freshRx++;}catch(IOException ignored){}SystemClock.sleep(45);}}catch(Exception e){c.err=e.getClass().getSimpleName();}
    try(Socket fresh=socket()){request(fresh);c.freshHttp=true;}catch(Exception e){c.err=e.getClass().getSimpleName();}
    try{request(keepSock);c.persistAfter=true;}catch(Exception e){c.err=e.getClass().getSimpleName();}
   });worker.setDaemon(true);worker.start();}
   tx[slot]++;boolean ok=false;try{ok=hit(w,nonce,++seq);}catch(IOException ignored){}if(ok){long at=ms();rx[slot]++;if(last!=0)maxGap=Math.max(maxGap,at-last);last=at;if(loss&&postFirst<0)postFirst=at-lostAt;}
   if(rx[0]>=6&&!f("seed").exists())mark("seed");
   if(pre&&ms()-preSince>=2200&&!f("predone").exists())mark("predone");
   if(loss&&ms()-lostAt>15000)break;
   SystemClock.sleep(45);
  } localEnd=w.getLocalPort();
 }
 if(worker!=null)worker.join(14500);
 req(lostAt>0&&freshStarted&&worker!=null&&!worker.isAlive(),"no valid loss/unfinished controls");
 req(local==localEnd,"socket identity changed");
 String metric=String.format(Locale.ROOT,"pre=%d/%d overlap=%d/%d preloss=%d/%d post0to5=%d/%d post5to15=%d/%d first_ms=%d maxgap_ms=%d fresh=%d/%d http=%s oldtcp=%s same_socket=true",rx[0],tx[0],rx[1],tx[1],rx[2],tx[2],rx[3],tx[3],rx[4],tx[4],postFirst,maxGap,c.freshRx,c.freshTx,c.freshHttp,c.persistAfter);
 z.putString("metric",metric);finish(Activity.RESULT_OK,z);
 }catch(Exception e){z.putString("fail",e.getClass().getSimpleName()+":"+e.getMessage());finish(Activity.RESULT_CANCELED,z);}finally{if(keep!=null)try{keep.close();}catch(IOException ignored){}}
 }
}