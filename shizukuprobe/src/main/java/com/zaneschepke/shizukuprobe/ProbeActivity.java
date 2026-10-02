package com.zaneschepke.shizukuprobe;
import android.app.Activity;
import android.os.Bundle;
import android.os.IBinder;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.widget.*;
import rikka.shizuku.Shizuku;

/** Independent, unmodified official API 13.1.5 client, not linked to the embedded fork. */
public class ProbeActivity extends Activity {
 private TextView output;
 private boolean bound;
 private final Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(new ComponentName("com.zaneschepke.shizukuprobe", ProbeService.class.getName())).daemon(false).processNameSuffix("probe").version(1);
 private final Shizuku.OnBinderReceivedListener received = () -> report("Binder received; request authorization to test a privileged operation.");
 private final Shizuku.OnBinderDeadListener dead = () -> report("Binder disconnected");
 private final Shizuku.OnRequestPermissionResultListener permission = (code,result) -> report("Authorization result: " + (result == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));
 private final ServiceConnection connection = new ServiceConnection() {
  public void onServiceConnected(ComponentName name, IBinder binder) {
   try { report(IProbe.Stub.asInterface(binder).identify()); }
   catch (Exception e) { report("UserService failed: " + e); }
  }
  public void onServiceDisconnected(ComponentName name) { report("UserService disconnected (revocation or stop)"); }
 };
 private void report(String text) { runOnUiThread(() -> output.setText(text)); }
 @Override public void onCreate(Bundle state) {
  super.onCreate(state);
  LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); layout.setPadding(32,48,32,32);
  output = new TextView(this); output.setText("Protocol probe: start WG Tunnel embedded server first. This APK contains the official client API, no forked server."); layout.addView(output);
  Button request = new Button(this); request.setText("1. Request Shizuku authorization"); layout.addView(request);
  request.setOnClickListener(v -> {
   try { if (!Shizuku.pingBinder()) { report("No Binder available"); return; } Shizuku.requestPermission(42); }
   catch (Exception e) { report("Request failed: " + e); }
  });
  Button test = new Button(this); test.setText("2. Check permission and start UserService"); layout.addView(test);
  test.setOnClickListener(v -> {
   try {
    if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) { report("Access denied; no privileged operation attempted"); return; }
    report("Server remote permission check=" + Shizuku.checkRemotePermission("android.permission.WRITE_SECURE_SETTINGS"));
    Shizuku.bindUserService(args,connection); bound = true;
   } catch (Exception e) { report("Privilege test failed: " + e); }
  });
  setContentView(layout);
  Shizuku.addBinderReceivedListenerSticky(received); Shizuku.addBinderDeadListener(dead); Shizuku.addRequestPermissionResultListener(permission);
 }
 @Override public void onDestroy() {
  Shizuku.removeBinderReceivedListener(received); Shizuku.removeBinderDeadListener(dead); Shizuku.removeRequestPermissionResultListener(permission);
  if (bound) try { Shizuku.unbindUserService(args,connection,true); } catch (Exception ignored) {}
  super.onDestroy();
 }
}
