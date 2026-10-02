package rikka.shizuku.server;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;
public class ConsentPackagePolicyTest {
    @Test public void reusedUidWithDifferentPackageLosesGrant() { assertFalse(ConsentPackagePolicy.stillBelongsToUid(List.of("old.app"),List.of("new.app"))); }
    @Test public void sameApprovedPackageRetainsGrant() { assertTrue(ConsentPackagePolicy.stillBelongsToUid(List.of("known.app"),List.of("known.app"))); }
    @Test public void sharedUidRemainsUidScoped() { assertTrue(ConsentPackagePolicy.stillBelongsToUid(List.of("known.app"),List.of("known.app","shared.app"))); }
    @Test public void missingPackageListNeverRestoresGrant() { assertFalse(ConsentPackagePolicy.stillBelongsToUid(null,List.of("app"))); }
    @Test public void uninstalledUidNeverRestoresGrant() { assertFalse(ConsentPackagePolicy.stillBelongsToUid(List.of("app"),List.of())); }
}
