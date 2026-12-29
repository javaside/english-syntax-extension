package dev.codetui.syntax.ai;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class ModelMasterTest {
    @Test void privateLocalOnly(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var env=new MockEnvironment().withProperty("local-console.directory",dir.toRealPath().toString());
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"));
        Path path=Files.writeString(dir.resolve("model-master"),"cd".repeat(32));
        Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------"));
        assertNull(ModelMaster.load(env));
        env.setActiveProfiles("local");
        assertNotNull(ModelMaster.load(env));
        var link=Files.createLink(dir.resolve("link"),path);
        assertNull(ModelMaster.load(env));
        Files.delete(link);
        Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-r--r--"));
        assertNull(ModelMaster.load(env));
        env.setProperty("quota.digest-key",java.util.Base64.getEncoder().withoutPadding().encodeToString(java.util.HexFormat.of().parseHex("cd".repeat(32))));
        Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------"));
        assertNull(ModelMaster.load(env));
        env.setProperty("quota.digest-key","");
        env.setProperty("models.master-key","invalid");
        Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------"));
        assertNull(ModelMaster.load(env));
    }
}
