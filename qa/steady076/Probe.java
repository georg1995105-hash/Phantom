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
 double[] segment(InputStream in,OutputStream out,ArrayList<Double> gaps)throws Exception{
  long start=now();
  out.write(("GET /qa-stream-segment HTTP/1.1\r\nHost: "+host+"\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));out.flush();long flushed=now();int firstByte=in.read();long first=now();req(firstByte==72,"bad status byte");String stat="H"+line(in);req(stat.startsWith("HTTP/1.1 200 "),"bad response");
  String l;boolean n=false,fixture=false;while(!(l=line(in)).isEmpty()){if(l.equalsIgnoreCase("Content-Length: "+len))n=true;if(l.equalsIgnoreCase("X-Test-Peer: synthetic-076"))fixture=true;}req(n&&fixture,"wrong endpoint or length");long headers=now();
  byte[] b=new byte[32768];long prev=now();for(int total=0;total<len;){int k=in.read(b,0,Math.min(b.length,len-total));if(k<=0)throw new EOFException();req(b[0]==90&&b[k-1]==90,"wrong payload");long ts=now();gaps.add(ms(ts-prev));prev=ts;total+=k;}long end=now();return new double[]{ms(flushed-start),ms(first-flushed),ms(headers-first),ms(end-headers)};
 }
 double pct(List<Double> a,double p){List<Double> v=new ArrayList<>(a);Collections.sort(v);return v.get((int)Math.ceil(p*v.size())-1);}

 static class U {int tx,rx,late,warm;ArrayList<Double> r=new ArrayList<>();}
 U echo(boolean negative)throws Exception{
  final int warm=negative?0:4,count=negative?1:96,n=warm+count; final long cadence=20000000L,drain=negative?400000000L:900000000L;
  long[] sent=new long[n];boolean[] got=new boolean[n];U u=new U();u.tx=count;
  long nonce=new java.security.SecureRandom().nextLong();
  byte[] b=new byte[120],r=new byte[180];new java.security.SecureRandom().nextBytes(b);
  System.arraycopy("PH-AUD1!".getBytes(StandardCharsets.US_ASCII),0,b,0,8);java.nio.ByteBuffer.wrap(b).putLong(8,nonce);
  try(DatagramSocket s=new DatagramSocket()){
   s.connect(InetAddress.getByName(host),34306);int issued=0;long next=now();
   DatagramPacket out=new DatagramPacket(b,b.length),answer=new DatagramPacket(r,r.length);
   while(true){
    long t=now();
    if(issued<n && t>=next){java.nio.ByteBuffer.wrap(b).putInt(16,issued);sent[issued]=now();s.send(out);next=sent[issued]+cadence;issued++;}
    if(issued==n && (u.rx+u.warm==n || now()>=sent[n-1]+drain))break;
    long limit=issued<n?next:sent[n-1]+drain;
    s.setSoTimeout((int)Math.max(1,Math.min(40,(limit-now()+999999)/1000000)));
    try{answer.setLength(r.length);s.receive(answer);}catch(SocketTimeoutException e){continue;}catch(PortUnreachableException e){if(negative)return u;throw e;}
    if(answer.getLength()!=b.length || java.nio.ByteBuffer.wrap(r).getLong(8)!=nonce)continue;
    int seq=java.nio.ByteBuffer.wrap(r).getInt(16);if(seq<0||seq>=issued||got[seq])continue;
    boolean valid=true;for(int k=0;k<b.length;k++)if((k<16||k>=20)&&b[k]!=r[k]){valid=false;break;}if(!valid)continue;
    got[seq]=true;if(seq<warm){u.warm++;continue;}double rtt=ms(now()-sent[seq]);u.rx++;u.r.add(rtt);if(rtt>250)u.late++;
   }
  }return u;
 }
 String udpMetrics(U x){return String.format(Locale.US," udp_tx=%d udp_rx=%d udp_lost=%d udp_p50_ms=%.2f udp_p95_ms=%.2f udp_max_ms=%.2f udp_late_250ms=%d warm_udp_rx=%d",x.tx,x.rx,x.tx-x.rx,x.rx>0?pct(x.r,.50):-1.0,x.rx>0?pct(x.r,.95):-1.0,x.rx>0?Collections.max(x.r):-1.0,x.late,x.warm);}
 public void onStart(){Bundle z=new Bundle();try{
   ConnectivityManager cm=(ConnectivityManager)getTargetContext().getSystemService(Context.CONNECTIVITY_SERVICE);
   if(mode.equals("off")){boolean usable=false;try(Socket s=socket()){segment(new BufferedInputStream(s.getInputStream()),s.getOutputStream(),new ArrayList<Double>());usable=true;}catch(Exception expected){}req(!usable,"TCP endpoint reachable without VPN");boolean uOn=false;try{uOn=echo(true).rx>0;}catch(SocketException noRoute){}req(!uOn,"UDP endpoint reachable without VPN");z.putString("negative","pass");finish(Activity.RESULT_OK,z);return;}
   Network vpn=cm.getActiveNetwork();NetworkCapabilities caps=cm.getNetworkCapabilities(vpn);req(vpn!=null&&caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),"not ordinary UID's active VPN");
   ArrayList<Double> segs=new ArrayList<>(),gaps=new ArrayList<>();double total=0,stalls=0,stallMs=0,worst=0;int pauses=0,connections=0;StringBuilder phase=new StringBuilder();
   try(Socket s=socket()){segment(new BufferedInputStream(s.getInputStream()),s.getOutputStream(),new ArrayList<Double>());}
   for(int burst=0;burst<3;burst++){long conn=now();try(Socket s=socket()){long connected=now();connections++;BufferedInputStream in=new BufferedInputStream(s.getInputStream());OutputStream out=s.getOutputStream();
    for(int k=0;k<4;k++){long t= k==0 ? conn : now();long guardStart=now();req(vpn.equals(cm.getActiveNetwork()),"default changed");long guarded=now();double[] ph=segment(in,out,gaps);double v=ms(now()-t);double c=(k==0?ms(connected-conn):0),g=ms(guarded-guardStart),other=v-c-g-ph[0]-ph[1]-ph[2]-ph[3];phase.append(String.format(Locale.US,"%d:%d:%.3f:%.3f:%.3f:%.3f:%.3f:%.3f:%.3f:%.3f;",burst,k,c,g,ph[0],ph[1],ph[2],ph[3],Math.max(0,other),v));segs.add(v);total+=v;worst=Math.max(worst,v);if(v>1000){stalls++;stallMs+=v-1000;}}
   }if(burst<2){SystemClock.sleep(350);pauses++;}}
   U ux=echo(false);req(vpn.equals(cm.getActiveNetwork()),"default changed at finish");z.putString("phase",phase.toString());z.putString("metric",String.format(Locale.US,"goodput_Mbps=%.3f seg_p50_ms=%.2f seg_p95_ms=%.2f seg_max_ms=%.2f read_gap_p95_ms=%.2f read_gap_max_ms=%.2f over_1s=%d over_1s_ms=%.2f bytes=%d requests=%d planned_tcp=%d retries=0 pauses=%d",12.0*len*8/(total*1000),pct(segs,.5),pct(segs,.95),worst,pct(gaps,.95),Collections.max(gaps),(int)stalls,stallMs,12*len,segs.size(),connections,pauses)+udpMetrics(ux));finish(Activity.RESULT_OK,z);
 }catch(Exception e){z.putString("fail",e.getClass().getSimpleName()+":"+e.getMessage());finish(Activity.RESULT_CANCELED,z);}}
}