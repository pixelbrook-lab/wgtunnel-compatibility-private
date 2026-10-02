package rikka.shizuku.server;

import android.os.IBinder;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import moe.shizuku.server.IShizukuApplication;
import org.junit.Test;
import static org.junit.Assert.*;

/** Exercises the production client manager; this is not an Android Binder runtime test. */
public class ClientAuthorizationTest {
    private static class Store extends ConfigManager {
        final Map<Integer, Boolean> grants = new HashMap<>();
        @Override public ConfigPackageEntry find(int uid) {
            if (!grants.containsKey(uid)) return null;
            return new ConfigPackageEntry() {
                public boolean isAllowed() { return grants.get(uid); }
                public boolean isDenied() { return !grants.get(uid); }
            };
        }
        @Override public void update(int uid, List<String> packages, int mask, int values) { grants.put(uid, (values & FLAG_ALLOWED) != 0); }
        @Override public void remove(int uid) { grants.remove(uid); }
    }
    private static class Endpoint {
        IBinder.DeathRecipient death;
        final IBinder binder = (IBinder) Proxy.newProxyInstance(IBinder.class.getClassLoader(), new Class[]{IBinder.class}, (p,m,a) -> {
            if (m.getName().equals("linkToDeath")) { death = (IBinder.DeathRecipient)a[0]; return null; }
            if (m.getReturnType() == boolean.class) return true;
            if (m.getReturnType() == int.class) return 0;
            return null;
        });
        final IShizukuApplication app = (IShizukuApplication) Proxy.newProxyInstance(IShizukuApplication.class.getClassLoader(), new Class[]{IShizukuApplication.class}, (p,m,a) -> m.getName().equals("asBinder") ? binder : null);
    }
    private ClientRecord attach(ClientManager<Store> manager, int uid, int pid, Endpoint endpoint) { return manager.addClient(uid, pid, endpoint.app, "test.client", 13); }
    @Test public void newClientCannotUsePrivilegesBeforeConsent() {
        var manager = new ClientManager<>(new Store()); attach(manager,10001,501,new Endpoint());
        assertThrows(SecurityException.class, () -> manager.requireClient(10001,501,true));
    }
    @Test public void persistedAllowRestoresAccess() {
        var store = new Store(); store.grants.put(10001,true);
        var manager = new ClientManager<>(store); var record = attach(manager,10001,501,new Endpoint());
        assertSame(record,manager.requireClient(10001,501,true));
    }
    @Test public void persistedDenyDoesNotAuthorize() {
        var store = new Store(); store.grants.put(10001,false);
        var manager = new ClientManager<>(store); attach(manager,10001,501,new Endpoint());
        assertThrows(SecurityException.class, () -> manager.requireClient(10001,501,true));
    }
    @Test public void anotherUidCannotBorrowGrantedPid() {
        var store = new Store(); store.grants.put(10001,true);
        var manager = new ClientManager<>(store); attach(manager,10001,501,new Endpoint());
        assertThrows(IllegalStateException.class, () -> manager.requireClient(10002,501,true));
    }
    @Test public void anotherPidMustAttachBeforeUsingGrant() {
        var store = new Store(); store.grants.put(10001,true);
        var manager = new ClientManager<>(store); attach(manager,10001,501,new Endpoint());
        assertThrows(IllegalStateException.class, () -> manager.requireClient(10001,502,true));
    }
    @Test public void sessionGrantDoesNotPersistToNewProcess() {
        var manager = new ClientManager<>(new Store());
        var first = attach(manager,10001,501,new Endpoint()); first.allowed = true;
        assertSame(first,manager.requireClient(10001,501,true));
        attach(manager,10001,502,new Endpoint());
        assertThrows(SecurityException.class, () -> manager.requireClient(10001,502,true));
    }
    @Test public void revokingAttachedRecordStopsSubsequentAccess() {
        var manager = new ClientManager<>(new Store());
        var record = attach(manager,10001,501,new Endpoint()); record.allowed = true;
        manager.requireClient(10001,501,true); record.allowed = false;
        assertThrows(SecurityException.class, () -> manager.requireClient(10001,501,true));
    }
    @Test public void binderDeathRemovesOnlyTheDeadProcess() {
        var manager = new ClientManager<>(new Store()); var endpoint = new Endpoint();
        attach(manager,10001,501,endpoint); var second = attach(manager,10001,502,new Endpoint());
        endpoint.death.binderDied();
        assertNull(manager.findClient(10001,501)); assertSame(second,manager.findClient(10001,502));
    }
}
