package dev.codetui.syntax.ai;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class ModelMaster {
    static SecretKeySpec load(Environment env) {
        try {
            String raw=env.getProperty("models.master-key");
            if(raw==null && Arrays.equals(env.getActiveProfiles(),new String[]{"local"})) {
                var root=Path.of(env.getProperty("local-console.directory",".real-local")).toAbsolutePath().normalize();
                var file=root.resolve("model-master");
                if(!root.equals(root.toRealPath()) || !safe(root,true) || !safe(file,false)) return null;
                try(var input=Files.newInputStream(file,NOFOLLOW_LINKS)) {
                    raw=new String(input.readNBytes(65),java.nio.charset.StandardCharsets.US_ASCII);
                }
            }
            if(raw==null || !raw.matches("[a-fA-F0-9]{64}")) return null;
            byte[] key=HexFormat.of().parseHex(raw);
            var digest=dev.codetui.syntax.quota.Ledger.decodeDigestKey(env.getProperty("quota.digest-key",""),env);
            if(Arrays.equals(key,new byte[32]) || java.security.MessageDigest.isEqual(key,digest)) return null;
            return new SecretKeySpec(key,"AES");
        } catch(IOException | RuntimeException unavailable) { return null; }
    }

    private static boolean safe(Path path,boolean directory) throws IOException {
        var a=Files.readAttributes(path,PosixFileAttributes.class,NOFOLLOW_LINKS);
        return a.owner().getName().equals(System.getProperty("user.name"))
                && a.permissions().equals(PosixFilePermissions.fromString(directory?"rwx------":"rw-------"))
                && (directory ? a.isDirectory() : a.isRegularFile() && a.size()==64
                    && Integer.valueOf(1).equals(Files.getAttribute(path,"unix:nlink",NOFOLLOW_LINKS)));
    }
}
