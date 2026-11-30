#!/usr/bin/env python3
"""Alternate TV fresh-install file source, not a replacement for stock Files.

Only for a disposable Leanback emulator. The fixture has no Internet permission,
contains no production code or key, and exposes exactly one read-only APK URI
to the genuine Android installer after a visible D-pad Center action.
"""
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import time
import zipfile

PKG = "xyz.wraithnet.otatestfiles"
NAME = "Phantom-public-full.apk"
MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
 package="xyz.wraithnet.otatestfiles">
 <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="28"/>
 <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES"/>
 <application android:label="OTA test files" android:debuggable="true"
 android:theme="@android:style/Theme.Material.NoActionBar">
 <activity android:name=".OpenActivity" android:exported="true"/>
 <provider android:name=".ReadOnlyApk" android:authorities="xyz.wraithnet.otatestfiles.apk"
 android:exported="false" android:grantUriPermissions="true"/>
 </application>
</manifest>"""
ACTIVITY = """package xyz.wraithnet.otatestfiles;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
public final class OpenActivity extends Activity {
 public void onCreate(Bundle state) {
  super.onCreate(state);
  LinearLayout layout = new LinearLayout(this);
  layout.setGravity(android.view.Gravity.CENTER);
  Button file = new Button(this);
  file.setText("Phantom-public-full.apk");
  file.setFocusable(true);
  file.setOnClickListener(v -> {
   Intent i = new Intent(Intent.ACTION_VIEW);
   i.setDataAndType(Uri.parse("content://xyz.wraithnet.otatestfiles.apk/apk"), "application/vnd.android.package-archive");
   i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
   startActivity(i);
  });
  layout.addView(file, new LinearLayout.LayoutParams(-2,-2));
  setContentView(layout);
  file.requestFocus();
 }
}"""
PROVIDER = """package xyz.wraithnet.otatestfiles;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
public final class ReadOnlyApk extends ContentProvider {
 private static final String NAME = "Phantom-public-full.apk";
 public boolean onCreate() { return true; }
 private File file(Uri uri) {
  if (!"/apk".equals(uri.getPath()) || !"xyz.wraithnet.otatestfiles.apk".equals(uri.getAuthority()))
   throw new IllegalArgumentException("Only the single fixture APK is available");
  return new File(getContext().getFilesDir(), NAME);
 }
 public String getType(Uri uri) { file(uri); return "application/vnd.android.package-archive"; }
 public Cursor query(Uri uri, String[] projection, String sel, String[] args, String order) {
  File f=file(uri);
  String[] keys = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
  MatrixCursor c=new MatrixCursor(keys);
  MatrixCursor.RowBuilder row=c.newRow();
  for(String k:keys) {
   if(OpenableColumns.DISPLAY_NAME.equals(k)) row.add(NAME);
   else if(OpenableColumns.SIZE.equals(k)) row.add(f.length());
   else row.add(null);
  }
  return c;
 }
 public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {
  if(!"r".equals(mode)) throw new FileNotFoundException("read only");
  return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY);
 }
 public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
 public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
 public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}"""

def prepare_source(apk, expected, tools, adb):
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1"
    assert "android.software.leanback" in adb("shell", "pm", "list", "features")
    assert not adb("shell", "pm", "list", "packages", PKG).strip(), "Fixture source already installed"
    assert not adb("shell", "pm", "list", "packages", "xyz.wraithnet.phantom").strip(), "Target is not a fresh installation"
    platforms = Path(os.environ["ANDROID_HOME"]) / "platforms"
    jars = sorted(platforms.glob("android-*/android.jar"))
    assert jars, "No Android SDK platform jar"
    jar = jars[-1]
    with tempfile.TemporaryDirectory(prefix="tv-ota-source-") as directory:
        root=Path(directory)
        manifest=root/"AndroidManifest.xml"
        manifest.write_text(MANIFEST)
        activity=root/"OpenActivity.java"
        activity.write_text(ACTIVITY)
        provider=root/"ReadOnlyApk.java"
        provider.write_text(PROVIDER)
        classes=root/"classes"
        classes.mkdir()
        def execute(*args):
            subprocess.run([str(x) for x in args], check=True, timeout=90)
        execute("javac","-source","8","-target","8","-classpath",jar,"-d",classes,activity,provider)
        execute(tools/"d8","--min-api","26","--lib",jar,"--output",root,*sorted(classes.rglob("*.class")))
        unsigned,aligned,signed=(root/name for name in ("unsigned.apk","aligned.apk","source.apk"))
        execute(tools/"aapt","package","-f","-M",manifest,"-I",jar,"-F",unsigned)
        with zipfile.ZipFile(unsigned,"a",compression=zipfile.ZIP_DEFLATED) as archive:
            archive.write(root/"classes.dex","classes.dex")
        execute(tools/"zipalign","-f","4",unsigned,aligned)
        key=root/"fixture.jks"
        execute("keytool","-genkeypair","-noprompt","-keystore",key,"-storepass","fixture-only",
                "-keypass","fixture-only","-alias","fixture","-keyalg","RSA","-keysize","2048",
                "-validity","1","-dname","CN=Disposable TV OTA file source")
        execute(tools/"apksigner","sign","--ks",key,"--ks-key-alias","fixture","--ks-pass","pass:fixture-only",
                "--key-pass","pass:fixture-only","--out",signed,aligned)
        execute(tools/"apksigner","verify",signed)
        assert adb("install","--no-incremental",str(signed),timeout=90) == "Performing Streamed Install\nSuccess" or (
            "package:"+PKG in adb("shell","pm","list","packages",PKG)), "Could not install file source fixture"
    # No target package install or permission grant here; stream the exact
    # public file into the file-source app only. ADB cannot open the installer.
    started=time.monotonic()
    with Path(apk).open("rb") as stream:
        subprocess.run(["adb","shell","-T",shlex.join(["run-as",PKG,"sh","-c","mkdir -p files && cat > files/"+NAME])],
                       stdin=stream,check=True,timeout=180)
    transferred=time.monotonic()-started
    observed=adb("shell","run-as",PKG,"sha256sum","files/"+NAME).split()[0]
    assert observed == expected, "File-source APK digest mismatch"
    assert not adb("shell","pm","list","packages","xyz.wraithnet.phantom").strip(), "Target unexpectedly installed before D-pad"
    return {"package":PKG,"file_sha256":observed,"file_bytes":Path(apk).stat().st_size,
            "adb_transport_seconds":transferred,"source_only_installed_by_adb":True}
