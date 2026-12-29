package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Ledger;
import dev.codetui.syntax.security.DeviceSessionService;
import jakarta.servlet.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@RestController
final class GatewayController {
    private final DeviceSessionService devices;
    private final Gateway gateway;

    GatewayController(DeviceSessionService devices,Gateway gateway) {
        this.devices=devices;
        this.gateway=gateway;
    }

    @PostMapping("/api/v1/ai/{route:core|repair|detail|sentence-details|correction|chat}")
    void post(@PathVariable String route,HttpServletRequest request,HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control","no-store");
        response.setContentType("application/json");
        try {
            String auth = request.getHeader("Authorization");
            var device = devices.requireLearningDevice(auth!=null && auth.startsWith("Bearer ")?auth.substring(7):null);
            var actor = device.actor();
            var client = Job.Client.valueOf(device.client().toUpperCase(Locale.ROOT));
            String header = request.getHeader("Idempotency-Key");
            if(header==null || Collections.list(request.getHeaders("Idempotency-Key")).size()!=1
                    || request.getQueryString()!=null || request.getContentType()==null
                    || !request.getContentType().split(";",2)[0].equalsIgnoreCase("application/json"))
                throw new IllegalArgumentException();
            UUID key = UUID.fromString(header);
            if(!key.toString().equalsIgnoreCase(header)) throw new IllegalArgumentException();
            byte[] bytes = request.getInputStream().readNBytes(262145);
            if(bytes.length>262144) throw new ResponseStatusException(CONTENT_TOO_LARGE,"INPUT_TOO_LARGE");
            String body = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            Job job = Job.parse(client,route,body);
            gateway.execute(actor,key,job,new Output(response,"text/event-stream".equals(request.getHeader("Accept"))));
        } catch(Job.UnsupportedVersion old) {
            json(response,400,new Gateway.Failure("UNSUPPORTED_TEMPLATE",null,false));
        } catch(Ledger.AlreadySubmitted old) {
            json(response,200,Map.of("requestId",old.requestId(),"status",old.status(),"usage",old.usage()));
        } catch(ResponseStatusException e) {
            json(response,e.getStatusCode().value(),new Gateway.Failure(Objects.requireNonNullElse(e.getReason(),"UNAUTHORIZED"),null,false));
        } catch(IllegalArgumentException | CharacterCodingException | tools.jackson.core.JacksonException invalid) {
            json(response,400,new Gateway.Failure("INVALID_JOB",null,false));
        } catch(UncheckedIOException closed) {
            // The peer has gone away; never append another terminal event.
        } catch(RuntimeException unavailable) {
            if(!response.isCommitted()) json(response,503,new Gateway.Failure("AI_UNAVAILABLE",null,false));
        }
    }

    private static void json(HttpServletResponse response,int status,Object value) throws IOException {
        response.setStatus(status);
        response.getOutputStream().write(Job.JSON.writeValueAsBytes(value));
    }

    private static final class Output implements Gateway.Connection {
        final HttpServletResponse response;
        final boolean stream;
        final StringBuilder buffer = new StringBuilder();
        Output(HttpServletResponse response,boolean stream) { this.response=response; this.stream=stream; }

        private void flush(String frame) {
            try {
                if(stream) response.setContentType("text/event-stream;charset=UTF-8");
                response.getOutputStream().write(frame.getBytes(UTF_8));
                response.flushBuffer();
            } catch(IOException e) { throw new UncheckedIOException(e); }
        }
        public void heartbeat() { flush(stream?": alive\n\n":" "); }
        public void reject(int status,Gateway.Event error) {
            if(response.isCommitted()) accept(error);
            else {
                try { json(response,status,error.data()); }
                catch(IOException e) { throw new UncheckedIOException(e); }
            }
        }
        public void accept(Gateway.Event e) {
            if(stream) flush("data: "+Job.JSON.writeValueAsString(e)+"\n\n");
            else switch(e.type()) {
                case "delta" -> buffer.append(((Gateway.Delta)e.data()).content());
                case "done" -> flush(Job.JSON.writeValueAsString(Map.of("requestId",e.requestId(),"text",buffer.toString())));
                case "error" -> {
                    if(!response.isCommitted()) response.setStatus(503);
                    flush(Job.JSON.writeValueAsString(e.data()));
                }
            }
        }
    }
}
