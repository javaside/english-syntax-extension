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

/** Deliberately not a Spring bean. Only the local fixture has a verified billing contract. */
final class CompatibleProvider implements Provider, AutoCloseable {
    private final HttpClient http;
    private final URI endpoint;
    private final String key;
    private final TaskRules rules;

    CompatibleProvider(int port,String key,TaskRules rules) {
        if(port<1 || port>65535 || key==null || key.isBlank()) throw new IllegalArgumentException();
        this.rules=Objects.requireNonNull(rules);
        this.key=key;
        endpoint=URI.create("http://127.0.0.1:"+port+"/v1/chat/completions");
        http=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofMillis(rules.silenceMillis())).build();
    }
    public void close() { http.close(); }

    private byte[] body(String prompt,int max,boolean stream) {
        var data=JSON.createObjectNode().put("model","local-fixture").put("reasoning_effort","none")
                .put("max_tokens",max).put("stream",stream);
        if(stream) data.putObject("stream_options").put("include_usage",true);
        data.putArray("messages").addObject().put("role","user").put("content",prompt);
        return JSON.writeValueAsBytes(data);
    }

    public Plan prepare(Job.Task task,String prompt) {
        int max=rules.limits().get(task).outputTokens();
        byte[] streaming=body(prompt,max,true), buffered=body(prompt,max,false);
        var bounds=rules.check(task,prompt,Math.max(streaming.length,buffered.length));
        return new Plan(bounds,(fallback,delta)->exchange(fallback?buffered:streaming,max,!fallback,delta));
    }

    private Outcome exchange(byte[] bytes,int max,boolean stream,Consumer<String> delta) {
        var request=HttpRequest.newBuilder(endpoint).header("Authorization","Bearer "+key)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        var reader=new Reader(bytes.length,max,delta);
        Thread worker=Thread.currentThread();
        Thread timer=Thread.startVirtualThread(()->reader.watch(worker));
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var input=response.body(); var in=new BufferedReader(new InputStreamReader(new Limited(input),UTF_8.newDecoder()))) {
                String type=response.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim();
                int status=response.statusCode();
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
                if(reader.expired() || !reader.emitted || reader.usage==null) throw new IOException();
                return new Outcome(Kind.USED,reader.usage,true);
            }
        } catch(InterruptedException | IOException | RuntimeException failure) {
            // Never expose request headers, body, upstream error or parser exceptions.
            return new Outcome(Kind.PLATFORM_ERROR,reader.usage,reader.emitted);
        } finally { timer.interrupt(); }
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
        boolean emitted;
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
                int reasoning=count(u.at("/completion_tokens_details/reasoning_tokens"),Math.min(completion,rules.hidden()));
                usage=new Usage(prompt,completion-reasoning,reasoning);
            }
            if(choices.isEmpty()) {
                if(usage==null) throw new IOException();
                return;
            }
            var message=choices.get(0).path(stream?"delta":"message");
            if(!message.isObject()) throw new IOException();
            var content=message.path("content");
            if(content.isMissingNode() || content.isNull()) return;
            if(!content.isString()) throw new IOException();
            if(!content.asString().isEmpty()) {
                deadline=System.nanoTime()+idle;
                emitted=true;
                delta.accept(content.asString());
            }
        }
        int count(JsonNode n,int bound) throws IOException {
            if(!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt()<0 || n.asInt()>bound) throw new IOException();
            return n.asInt();
        }
    }
}
