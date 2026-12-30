package dev.codetui.syntax.ai;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.UnaryOperator;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.*;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import static dev.codetui.syntax.ai.ManagedProfiles.*;

/** Fresh direct connection per attempt. TLS sees the original DNS name, never an IP URL. */
final class PublicHttps {
    private final UnaryOperator<URI> target;
    PublicHttps() { this(UnaryOperator.identity()); }
    PublicHttps(UnaryOperator<URI> target) { this.target=target; }

    static String base(String value) {
        URI uri=URI.create(value);
        String host=uri.getHost();
        if(value.length()>512 || !"https".equals(uri.getScheme()) || host==null || host.length()>253
                || !host.matches("[A-Za-z0-9.-]+\\.[A-Za-z]{2,63}") || !host.equals(uri.getRawAuthority())
                || uri.getRawQuery()!=null || uri.getRawFragment()!=null
                || !uri.getRawPath().matches("(/[a-zA-Z0-9_-][a-zA-Z0-9._~-]*)*/?")) throw new IllegalArgumentException();
        return value.endsWith("/")?value.substring(0,value.length()-1):value;
    }
    static InetAddress pin(InetAddress[] answers) throws UnknownHostException {
        if(answers.length==0) throw new UnknownHostException();
        for(var ip:answers) {
            byte[] b=ip.getAddress();
            int a=b[0]&255,c=b[1]&255,d=b[2]&255;
            if(b.length==4) {
                if(a==0 || a==10 || a==127 || a>=224 || a==100 && c>=64 && c<=127
                        || a==169 && c==254 || a==172 && c>=16 && c<=31
                        || a==192 && (c==0 || c==168 || c==88 && d==99)
                        || a==198 && (c==18 || c==19 || c==51 && d==100)
                        || a==203 && c==0 && d==113 || ip.getHostAddress().equals("168.63.129.16"))
                    throw new UnknownHostException();
            // Global unicast only; exclude protocol assignments, documentation and tunnel ranges.
            } else if((a&224)!=32 || a==32 && (c==1 && (d<2 || d==13 && (b[3]&255)==184) || c==2)
                    || a==63 && (c==254 || c==255)) throw new UnknownHostException();
        }
        return answers[0];
    }
    private record Pinned(String host,InetAddress address) implements DnsResolver {
        public InetAddress[] resolve(String name) throws UnknownHostException {
            if(!host.equalsIgnoreCase(name)) throw new UnknownHostException();
            return new InetAddress[]{address};
        }
        public String resolveCanonicalHostname(String name) { return host; }
    }
    private static Pinned resolver(String host,int ms) throws IOException {
        var lookup=new FutureTask<>(()->pin(InetAddress.getAllByName(host+".")));
        Thread.startVirtualThread(lookup);
        try {
            var address=lookup.get(ms,TimeUnit.MILLISECONDS);
            return new Pinned(host,address);
        } catch(ExecutionException e) { throw new UnknownHostException(); }
        catch(TimeoutException | InterruptedException e) { throw new SocketTimeoutException(); }
        finally { lookup.cancel(true); }
    }
    interface Consume<T> { T read(int status,String type,InputStream body) throws IOException; }
    <T> T send(String url,Credentials credentials,int ms,byte[] payload,Consume<T> consume) throws IOException {
        URI source=URI.create(base(url)+(payload==null?"/models":"/chat/completions"));
        URI endpoint=target.apply(source);
        var timeout=Timeout.ofMilliseconds(ms);
        var manager=PoolingHttpClientConnectionManagerBuilder.create().setDefaultConnectionConfig(ConnectionConfig.custom()
                .setConnectTimeout(timeout).setSocketTimeout(timeout).build());
        if(source.equals(endpoint)) {
            var pinned=resolver(source.getHost(),ms);
            var tls=org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy.createDefault();
            manager.setDnsResolver(pinned).setTlsSocketStrategy((socket,host,port,attachment,context)->{
                if(!host.equalsIgnoreCase(pinned.host()) || port!=443 || !pinned.address().equals(socket.getInetAddress()))
                    throw new IOException();
                return tls.upgrade(socket,host,port,attachment,context);
            });
        }
        else if(!"127.0.0.1".equals(endpoint.getHost())) throw new IOException();
        HttpUriRequestBase request=payload==null?new HttpGet(endpoint):new HttpPost(endpoint);
        request.setHeader("Authorization","Bearer "+credentials.apiKey());
        credentials.headers().forEach(request::setHeader);
        if(payload!=null) request.setEntity(new ByteArrayEntity(payload,ContentType.APPLICATION_JSON));
        try(var client=HttpClients.custom().setConnectionManager(manager.build()).disableRedirectHandling()
                .disableAutomaticRetries().disableCookieManagement().disableAuthCaching().disableContentCompression().build();
            var response=client.executeOpen(null,request,null)) {
            try {
                var type=response.getFirstHeader("Content-Type");
                return consume.read(response.getCode(),type==null?"":type.getValue().split(";",2)[0].trim(),
                        response.getEntity()==null?InputStream.nullInputStream():response.getEntity().getContent());
            } finally { request.cancel(); } // no unbounded entity drain on failure
        }
    }
    List<String> models(String url,Credentials credentials,int ms) throws IOException {
        base(url);
        int limit=Math.min(ms,15000);
        var work=new FutureTask<List<String>>(() -> send(url,credentials,limit,null,(status,type,input)->{
            if(status!=200 || !type.equalsIgnoreCase("application/json")) throw new IOException();
            byte[] bytes=input.readNBytes(524289);
            if(bytes.length>524288) throw new IOException();
            var data=Job.JSON.readTree(bytes).path("data");
            if(!data.isArray() || data.size()>4096) throw new IOException();
            var ids=new LinkedHashSet<String>();
            for(var item:data) {
                var id=item.path("id");
                if(id.isString() && id.asString().matches(MODEL_ID) && !credentials.contains(id.asString())) ids.add(id.asString());
            }
            return List.copyOf(ids);
        }));
        Thread.startVirtualThread(work);
        try { return work.get(limit,TimeUnit.MILLISECONDS); }
        catch(ExecutionException | TimeoutException | InterruptedException e) { throw new IOException(); }
        finally { work.cancel(true); }
    }
}
