package qa.phantom.tventry;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.ComponentName;
import android.os.Bundle;
public final class Launch extends Instrumentation {
    private boolean transfer;
    @Override public void onCreate(Bundle args) { super.onCreate(args);transfer=args!=null && "transfer".equals(args.getString("mode"));start(); }
    private void measureTransfer() throws Exception {
        android.net.ConnectivityManager cm=(android.net.ConnectivityManager)getTargetContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        android.net.NetworkCapabilities cap=cm.getNetworkCapabilities(cm.getActiveNetwork());
        if(cap==null||!cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))throw new IllegalStateException("not on the VPN");
        byte[] body=new byte[1048576]; new java.security.SecureRandom().nextBytes(body);
        byte[] want=java.security.MessageDigest.getInstance("SHA-256").digest(body);
        java.net.InetAddress address=java.net.InetAddress.getByAddress(new byte[]{(byte)198,18,0,1});
        try (java.net.Socket s=new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(address,34301),6000);s.setSoTimeout(15000);
            java.io.OutputStream out=s.getOutputStream();
            out.write("POST /VpnTransfer HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nContent-Length: 1048576\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"));out.write(body);out.flush();
            java.io.BufferedInputStream in=new java.io.BufferedInputStream(s.getInputStream());
            java.io.ByteArrayOutputStream hdr=new java.io.ByteArrayOutputStream();int trailing=0;
            while(hdr.size()<4096 && trailing!=0x0d0a0d0a) {int b=in.read();if(b<0)throw new java.io.EOFException("no HTTP header");hdr.write(b);trailing=trailing<<8|b;}
            String headers=hdr.toString("US-ASCII"); if(trailing!=0x0d0a0d0a||!headers.matches("(?s)^HTTP/1\\.[01] 200\\b.*"))throw new java.io.IOException("no 200");
            byte[] buf=new byte[8192];int pos=0,n;
            while((n=in.read(buf))!=-1) {if(pos+n>body.length)throw new java.io.IOException("oversize body");
                for(int i=0;i<n;++i)if(buf[i]!=want[(pos+i)&31])throw new java.io.IOException("wrong echo");pos+=n;}
            if(pos!=body.length)throw new java.io.EOFException("truncated after "+pos);
        }
    }
    @Override public void onStart() {
        Bundle result=new Bundle();
        try {
            if(transfer){measureTransfer();result.putString("verified","1048576_up_1048576_down");finish(Activity.RESULT_OK,result);return;}
            final String pkg="xyz.wraithnet.phantom";
            Context c=getTargetContext();
            Intent i=c.getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
            if(i==null||i.getComponent()==null||!pkg.equals(i.getComponent().getPackageName())||
                !Intent.ACTION_MAIN.equals(i.getAction())||!i.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER))
                throw new IllegalStateException("No Android system Leanback launch intent");
            ComponentName n=i.getComponent();
            result.putString("resolved",n.flattenToShortString());
            result.putString("action",i.getAction());
            result.putString("category",Intent.CATEGORY_LEANBACK_LAUNCHER);
            c.startActivity(i);
            finish(Activity.RESULT_OK,result);
        } catch(Throwable e) {result.putString("problem",e.getClass().getSimpleName());finish(Activity.RESULT_CANCELED,result);}
    }
}