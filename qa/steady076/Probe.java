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
 double pct(List<Double> a,double p){List<Double> v=new ArrayList<>(a);Collections.sort(v);return v.get((int)Math.ceil(p*v.size())-1);}
 public void onStart(){Bundle z=new Bundle();try{
   ConnectivityManager cm=(ConnectivityManager)getTargetContext().getSystemService(Context.CONNECTIVITY_SERVICE);
   if(mode.equals("off")){boolean usable=false;try(Socket s=socket()){segment(new BufferedInputStream(s.getInputStream()),s.getOutputStream(),new ArrayList<Double>());usable=true;}catch(Exception expected){}req(!usable,"endpoint reachable without VPN");z.putString("negative","pass");finish(Activity.RESULT_OK,z);return;}
   Network vpn=cm.getActiveNetwork();NetworkCapabilities caps=cm.getNetworkCapabilities(vpn);req(vpn!=null&&caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),"not ordinary UID's active VPN");
   ArrayList<Double> segs=new ArrayList<>(),gaps=new ArrayList<>();double total=0,stalls=0,stallMs=0,worst=0;int pauses=0,connections=0;
   try(Socket s=socket()){segment(new BufferedInputStream(s.getInputStream()),s.getOutputStream(),new ArrayList<Double>());}
   for(int burst=0;burst<3;burst++){long conn=now();try(Socket s=socket()){connections++;BufferedInputStream in=new BufferedInputStream(s.getInputStream());OutputStream out=s.getOutputStream();
    for(int k=0;k<4;k++){long t= k==0 ? conn : now();req(vpn.equals(cm.getActiveNetwork()),"default changed");segment(in,out,gaps);double v=ms(now()-t);segs.add(v);total+=v;worst=Math.max(worst,v);if(v>1000){stalls++;stallMs+=v-1000;}}
   }if(burst<2){SystemClock.sleep(350);pauses++;}}
   req(vpn.equals(cm.getActiveNetwork()),"default changed at finish");z.putString("metric",String.format(Locale.US,"goodput_Mbps=%.3f seg_p50_ms=%.2f seg_p95_ms=%.2f seg_max_ms=%.2f read_gap_p95_ms=%.2f read_gap_max_ms=%.2f over_1s=%d over_1s_ms=%.2f bytes=%d requests=%d planned_tcp=%d retries=0 pauses=%d",12.0*len*8/(total*1000),pct(segs,.5),pct(segs,.95),worst,pct(gaps,.95),Collections.max(gaps),(int)stalls,stallMs,12*len,segs.size(),connections,pauses));finish(Activity.RESULT_OK,z);
 }catch(Exception e){z.putString("fail",e.getClass().getSimpleName()+":"+e.getMessage());finish(Activity.RESULT_CANCELED,z);}}
}