package dev.codetui.syntax.ai;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@org.springframework.stereotype.Service
public final class ModelMaster {
    private record Keys(SecretKeySpec master,byte[] id,byte[] digest) {}
    private volatile Keys keys;
    private final Environment env;

    public ModelMaster(Environment env) {
        this.env=env;
        keys=read();
    }
    private Keys read() {
        var digest=dev.codetui.syntax.quota.Ledger.decodeDigestKey(env.getProperty("quota.digest-key",""),env);
        var master=load(env,digest);
        return new Keys(master,master==null?null:hash(master.getEncoded()),digest);
    }
    private static byte[] hash(byte[] bytes) {
        try { return java.security.MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    SecretKeySpec master() { return keys.master; }
    byte[] id() { return keys.id.clone(); }
    public boolean digestReady() { return keys.digest.length>=32; }
    public javax.crypto.Mac mac() throws java.security.GeneralSecurityException {
        var mac=javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(keys.digest,"HmacSHA256"));
        return mac;
    }
    public boolean empty() { return keys.master==null && keys.digest.length==0; }

    // Only accept the receipt of the exclusive issuer, never reload arbitrary files on demand.
    public synchronized boolean activate(Path directory,String receipt) {
        if(!empty() || !Arrays.equals(env.getActiveProfiles(),new String[]{"local"})
                || env.containsProperty("models.master-key") || env.containsProperty("quota.digest-key")
                || !directory.equals(Path.of(env.getProperty("local-console.directory",".real-local")).toAbsolutePath().normalize())) return false;
        var candidate=read();
        if(candidate.master==null || candidate.digest.length!=32 || Arrays.equals(candidate.master.getEncoded(),candidate.digest)) return false;
        var hex=HexFormat.of();
        if(!receipt.equals(hex.formatHex(candidate.id)+hex.formatHex(hash(candidate.digest))+"\n")) return false;
        keys=candidate;
        return true;
    }

    static SecretKeySpec load(Environment env) {
        return new ModelMaster(env).master();
    }
    private static SecretKeySpec load(Environment env,byte[] digest) {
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
