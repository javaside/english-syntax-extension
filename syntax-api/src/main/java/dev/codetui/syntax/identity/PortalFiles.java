package dev.codetui.syntax.identity;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Only the trusted local build may write dist. Recheck after opening for watch rebuilds. */
public record PortalFiles(Path cwd) {
    public byte[] worker() throws IOException { return load(null,true); }
    byte[] read(String asset) throws IOException {
        if(asset!=null && !asset.matches("[A-Za-z0-9_-]{1,128}-[A-Za-z0-9_-]{8}\\.(js|css|woff2|png|webp|svg)"))
            throw new IOException();
        return load(asset,false);
    }
    private byte[] load(String asset,boolean worker) throws IOException {
        Path root=cwd.endsWith("syntax-api") ? cwd.getParent() : cwd;
        Path dist=root.toRealPath().resolve("syntax-portal/dist");
        Path file=worker?dist.resolve("worker.mjs"):asset==null ? dist.resolve("index.html") : dist.resolve("assets").resolve(asset);
        Object key=check(file);
        try(var stream=Files.newInputStream(file,NOFOLLOW_LINKS)) {
            if(!key.equals(check(file))) throw new IOException();
            return stream.readAllBytes();
        }
    }
    private Object check(Path file) throws IOException {
        if(!file.equals(file.toRealPath())) throw new IOException();
        var attrs=Files.readAttributes(file,BasicFileAttributes.class,NOFOLLOW_LINKS);
        if(!attrs.isRegularFile() || attrs.fileKey()==null || !Integer.valueOf(1).equals(Files.getAttribute(file,"unix:nlink",NOFOLLOW_LINKS)))
            throw new IOException();
        return attrs.fileKey();
    }
}
