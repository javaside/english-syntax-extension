package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Settlement.*;
import tools.jackson.databind.JsonNode;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static dev.codetui.syntax.ai.Job.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.codetui.syntax.ai.ManagedProfiles.*;

/** Real requests use a pinned public destination. JDK loopback client is fixture-only. */
final class CompatibleProvider implements Provider, AutoCloseable {
    private final HttpClient http;
    private final URI endpoint;
    private final String key;
    private final TaskRules rules;

    private final boolean flash;
    private static URI loopback(int port,String path) {
        if(port<1 || port>65535) throw new IllegalArgumentException();
        return URI.create("http://127.0.0.1:"+port+path);
    }
    CompatibleProvider(int port,String key,TaskRules rules) {
        this(loopback(port,"/v1/chat/completions"),key,rules,false);
    }
    static CompatibleProvider flash(int port,String key) {
        return new CompatibleProvider(loopback(port,"/chat/completions"),key,OfficialService.rules(),true);
    }
    static CompatibleProvider flash(String key) {
        var s=ManagedProfiles.LEGACY;
        return new CompatibleProvider(s,s.price(OfficialService.VERSION),new Credentials(key,Map.of()),new PublicHttps());
    }
    private final Settings settings;
    private final Credentials credentials;
    private final PublicHttps net;
    CompatibleProvider(Settings settings,Price price,Credentials credentials,PublicHttps net) {
        this.settings=settings;
        this.credentials=credentials;
        this.net=net;
        key=credentials.apiKey();
        http=null;
        endpoint=null;
        flash=true;
        var limits=new EnumMap<Job.Task,TaskRules.Limit>(Job.Task.class);
        int max=settings.maxOutput(),input=OfficialService.MAX_INPUT;
        for(var task:Job.Task.values()) limits.put(task,new TaskRules.Limit(input,max,price.micros(input,max,0)));
        rules=new TaskRules(price.version(),input+max,0,settings.timeoutMs(),limits);
    }
    boolean containsCredential(String response) { return credentials.contains(response); }
    boolean isFlash() { return flash; }
    private CompatibleProvider(URI endpoint,String key,TaskRules rules,boolean flash) {
        if(key==null || key.isBlank()) throw new IllegalArgumentException();
        this.rules=Objects.requireNonNull(rules);
        settings=flash?ManagedProfiles.LEGACY:null;
        credentials=new Credentials(key,Map.of());
        net=null;
        this.key=key;
        this.endpoint=endpoint;
        this.flash=flash;
        http=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofMillis(rules.silenceMillis())).build();
    }
    public void close() { if(http!=null) http.close(); }

    static int minimumInput(Job.Task task,String prompt,Settings settings) {
        return 1024+body(task,prompt,settings.maxOutput(),settings.stream(),settings).length;
    }
    private static byte[] body(Job.Task task,String prompt,int max,boolean stream,Settings s) {
        boolean openAI=s!=null && "api.openai.com".equalsIgnoreCase(URI.create(s.baseUrl()).getHost());
        var data=JSON.createObjectNode().put("model",s==null?"local-fixture":s.model())
                .put(openAI?"max_completion_tokens":"max_tokens",max).put("stream",stream);
        String thinking=s==null?"NONE":s.thinking();
        if(thinking.equals("DEEPSEEK_OFF")) data.putObject("thinking").put("type","disabled");
        else if(!thinking.equals("DEFAULT")) data.put("reasoning_effort",thinking.toLowerCase(Locale.ROOT));
        if(s!=null && task!=Job.Task.CHAT) data.putObject("response_format").put("type","json_object");
        if(stream) data.putObject("stream_options").put("include_usage",true);
        data.putArray("messages").addObject().put("role","user").put("content",prompt);
        return JSON.writeValueAsBytes(data);
    }

    public Plan prepare(Job.Task task,String prompt) {
        int max=rules.limits().get(task).outputTokens();
        boolean stream=settings==null || settings.stream();
        byte[] streaming=body(task,prompt,max,stream,settings), buffered=body(task,prompt,max,false,settings);
        var bounds=rules.check(task,prompt,inputBound(Math.max(streaming.length,buffered.length)));
        return new Plan(bounds,(fallback,delta)->exchange(fallback?buffered:streaming,max,stream && !fallback,delta));
    }

    // Conservative estimate, not a tokenizer guarantee. Include provider-side chat framing.
    private int inputBound(int bytes) { return flash ? Math.addExact(bytes,1024) : bytes; }

    private Outcome exchange(byte[] bytes,int max,boolean stream,Consumer<String> delta) {
        var reader=new Reader(inputBound(bytes.length),max,delta);
        Thread worker=Thread.currentThread();
        Thread timer=Thread.startVirtualThread(()->reader.watch(worker));
        try {
            if(net!=null) return net.send(settings.baseUrl(),credentials,rules.silenceMillis(),bytes,
                    (status,type,input)->parse(reader,stream,status,type,input));
            var request=HttpRequest.newBuilder(endpoint).header("Authorization","Bearer "+key)
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var input=response.body()) {
                return parse(reader,stream,response.statusCode(),response.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim(),input);
            }
        } catch(InterruptedException | IOException | RuntimeException failure) {
            // PublicHttps cancels after the parser returns. Closing a chunked entity can
            // then fail before the HTTP trailer arrives, even after a complete SSE [DONE].
            if(failure instanceof IOException && reader.completed!=null && !reader.expired())
                return reader.completed;
            return new Outcome(Kind.PLATFORM_ERROR,reader.usage,reader.emitted,
                    reader.expired() || failure instanceof HttpTimeoutException || failure instanceof SocketTimeoutException ? Reason.TIMEOUT : reader.failure);
        } finally { timer.interrupt(); }
    }
    private Outcome parse(Reader reader,boolean stream,int status,String type,InputStream input) throws IOException {
                var in=new BufferedReader(new InputStreamReader(new Limited(input),UTF_8.newDecoder()));
                reader.failure=switch(status) {
                    case 200 -> Reason.RESPONSE;
                    case 401,403 -> Reason.AUTH;
                    case 402 -> Reason.BALANCE;
                    case 429 -> Reason.RATE_LIMIT;
                    default -> status>=400 && status<500 ? Reason.REQUEST : Reason.PROVIDER;
                };
                if(status==200 && type.equalsIgnoreCase("text/event-stream")) reader.events(in);
                else if(type.equalsIgnoreCase("application/json") && (status==200 || status==400)) {
                    var text=new StringWriter();
                    in.transferTo(text);
                    var json=JSON.readTree(text.toString());
                    if(status==400 && stream && rejected(json) && !reader.expired())
                        return new Outcome(Kind.CAPABILITY_REJECTED,null,false);
                    if(status!=200) throw new IOException();
                    reader.consume(json,false);
                } else throw new IOException();
                if(net!=null && !reader.expired() && reader.stopped) reader.emit("",true);
                if(reader.expired() || !reader.emitted || flash && !reader.stopped) throw new IOException();
                if(reader.usage==null) return new Outcome(Kind.PLATFORM_ERROR,null,true,Reason.MISSING_USAGE);
                var result=new Outcome(Kind.USED,reader.usage,true);
                if(net!=null && type.equalsIgnoreCase("text/event-stream")) reader.completed=result;
                return result;
    }

    private static boolean rejected(JsonNode root) {
        var error=root.path("error");
        return root.size()==1 && error.isObject() && "unsupported_parameter".equals(error.path("code").stringValue())
                && "stream".equals(error.path("param").stringValue());
    }

    // Bound the entire response, including comments, malformed lines and non-content fields.
    private static final class Limited extends FilterInputStream {
        int remaining=2*1024*1024;
        Limited(InputStream input) { super(input); }
        @Override public int read(byte[] b,int off,int len) throws IOException {
            int count=super.read(b,off,Math.min(len,remaining+1));
            if(count>0 && (remaining-=count)<0) throw new IOException();
            return count;
        }
        @Override public int read() throws IOException {
            int value=super.read();
            if(value>=0 && --remaining<0) throw new IOException();
            return value;
        }
    }

    private final class Reader {
        final int input,max;
        final Consumer<String> delta;
        final long idle=TimeUnit.MILLISECONDS.toNanos(rules.silenceMillis());
        volatile long deadline=System.nanoTime()+idle;
        Usage usage;
        Outcome completed;
        Reason failure=Reason.TRANSPORT;
        boolean emitted,finished,stopped;
        Reader(int input,int max,Consumer<String> delta) { this.input=input; this.max=max; this.delta=delta; }
        boolean expired() { return System.nanoTime()-deadline>=0 || Thread.currentThread().isInterrupted(); }
        void watch(Thread worker) {
            try {
                while(!expired()) TimeUnit.NANOSECONDS.sleep(deadline-System.nanoTime());
                if(!Thread.currentThread().isInterrupted()) worker.interrupt();
            } catch(InterruptedException finished) { /* request finished */ }
        }
        void events(BufferedReader in) throws IOException {
            var data=new StringBuilder();
            for(String line;(line=in.readLine())!=null;) {
                if(expired()) throw new IOException();
                if(line.startsWith("data:")) data.append(line.substring(5)).append('\n');
                if(!line.isEmpty() || data.isEmpty()) continue;
                String payload=data.toString().trim();
                if(payload.equals("[DONE]")) return;
                consume(JSON.readTree(payload),true);
                data.setLength(0);
            }
            throw new EOFException();
        }
        void consume(JsonNode json,boolean stream) throws IOException {
            JsonNode choices=json.path("choices");
            if(!choices.isArray() || choices.size()>1 || json.has("error") || usage!=null || expired()) throw new IOException();
            if(json.hasNonNull("usage")) {
                var u=json.get("usage");
                int prompt=count(u.path("prompt_tokens"),input);
                int completion=count(u.path("completion_tokens"),max);
                var reasoning=u.at("/completion_tokens_details/reasoning_tokens");
                if(flash) {
                    if(prompt==0 || completion==0 || u.has("total_tokens") && count(u.get("total_tokens"),input+max)!=prompt+completion)
                        throw new IOException();
                    if(!reasoning.isMissingNode() && !reasoning.isNull()) count(reasoning,completion);
                    // DeepSeek includes reasoning in completion_tokens at the same output rate.
                    usage=new Usage(prompt,completion,0,net==null?0:cached(u,prompt));
                } else {
                    int hidden=count(reasoning,Math.min(completion,rules.hidden()));
                    usage=new Usage(prompt,completion-hidden,hidden);
                }
            }
            if(choices.isEmpty()) {
                if(usage==null) throw new IOException();
                return;
            }
            var choice=choices.get(0);
            if(flash) {
                if(finished) throw new IOException();
                if(choice.hasNonNull("finish_reason")) {
                    finished=true;
                    stopped="stop".equals(choice.path("finish_reason").stringValue());
                    // Failed completion: drain a possible usage-only frame, never emit the failed delta.
                    if(!stopped) {
                        var finish=choice.path("finish_reason").stringValue();
                        if("length".equals(finish)) failure=Reason.LENGTH;
                        if("content_filter".equals(finish)) failure=Reason.FILTER;
                        return;
                    }
                }
            }
            var message=choice.path(stream?"delta":"message");
            if(!message.isObject()) throw new IOException();
            var content=message.path("content");
            if(content.isMissingNode() || content.isNull()) return;
            if(!content.isString()) throw new IOException();
            if(!content.asString().isEmpty()) {
                deadline=System.nanoTime()+idle;
                emit(content.asString(),net==null);
            }
        }
        // Hold only suffixes that could complete a credential in a later SSE frame.
        String pending="";
        void emit(String value,boolean flush) throws IOException {
            String text=pending+value;
            if(net!=null && containsCredential(text)) throw new IOException();
            int end=text.length();
            if(!flush) {
                end=safeEnd(text,key,end);
                for(String header:credentials.headers().values()) end=safeEnd(text,header,end);
            }
            pending=text.substring(end);
            if(end>0) {
                emitted=true;
                delta.accept(text.substring(0,end));
            }
        }
        int safeEnd(String text,String secret,int end) {
            for(int i=Math.max(0,text.length()-secret.length()+1);i<end;i++)
                if(secret.regionMatches(0,text,i,text.length()-i)) return i;
            return end;
        }
        int cached(JsonNode u,int prompt) {
            try {
                var standard=u.at("/prompt_tokens_details/cached_tokens");
                int hit=standard.isMissingNode()?count(u.path("prompt_cache_hit_tokens"),prompt):count(standard,prompt);
                if(u.has("prompt_cache_hit_tokens") && count(u.get("prompt_cache_hit_tokens"),prompt)!=hit) return 0;
                if(u.has("prompt_cache_miss_tokens") && count(u.get("prompt_cache_miss_tokens"),prompt)+hit!=prompt) return 0;
                return hit;
            } catch(IOException uncertain) { return 0; }
        }
        int count(JsonNode n,int bound) throws IOException {
            if(!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt()<0 || n.asInt()>bound) throw new IOException();
            return n.asInt();
        }
    }
}
