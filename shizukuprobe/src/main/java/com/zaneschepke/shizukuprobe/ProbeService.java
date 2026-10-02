package com.zaneschepke.shizukuprobe;
public class ProbeService extends IProbe.Stub {
 public ProbeService() {}
 @Override public String identify() { return "UserService UID=" + android.os.Process.myUid() + ", PID=" + android.os.Process.myPid(); }
 @Override public void destroy() { System.exit(0); }
}
