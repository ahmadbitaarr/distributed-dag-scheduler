package edu.vt.dag;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static edu.vt.dag.Model.*;

/**
 * Completed-object index deliberately lives for one service process; files are retained.
 *
 * <p><b>Capacity (MS5, Team 1 §4.7.1).</b> MAX_STORE_BYTES (0 = unlimited) bounds the bytes of
 * published objects plus uploads in flight. An upload that would exceed it is refused before any
 * byte is written, with 507 STORE_FULL, so a full store fails clearly instead of filling the disk.
 *
 * <p><b>Space recovery (Team 1 §4.3.5).</b> DELETE is allowed only for attempt-scoped keys
 * (runs/...). Client source objects (inputs/...) are never deleted. The scheduler deletes only the
 * keys of attempts that can never be accepted (cancelled, expired or failed copies); accepted
 * outputs and the inputs bound to live attempts are therefore never removed. A copy that keeps
 * uploading after it lost (a "stale upload") can recreate such an object; the scheduler deletes the
 * attempt's keys again when the copy confirms its stop, and the cap bounds whatever remains.
 */
public final class ArtifactMain {
    record Stored(Artifact descriptor,Path file) {}
    public static void main(String[] args) throws Exception {
        start(HttpSupport.envInt("PORT",8081),Path.of(HttpSupport.env("DATA_DIR",".runtime/objects")),Long.parseLong(HttpSupport.env("MAX_STORE_BYTES","0")));
    }
    /** Starts the service with no capacity bound; port 0 picks an ephemeral port (tests). */
    public static com.sun.net.httpserver.HttpServer start(int port,Path data) throws IOException {return start(port,data,0);}
    /** Starts the service; maxBytes 0 means unlimited. */
    public static com.sun.net.httpserver.HttpServer start(int port,Path data,long maxBytes) throws IOException {
        if(maxBytes<0)throw new IllegalArgumentException("MAX_STORE_BYTES must be zero or positive");
        Files.createDirectories(data);
        var index=new ConcurrentHashMap<String,Stored>();
        var used=new AtomicLong();          // published bytes plus reservations for uploads in flight
        Object[] locks=new Object[64];Arrays.setAll(locks,i->new Object());
        return HttpSupport.serve(port,ex->{
            String path=ex.getRequestURI().getPath(),method=ex.getRequestMethod();
            if(path.equals("/health")||path.equals("/v1/health")) {HttpSupport.method(ex,"GET");HttpSupport.send(ex,200,Map.of("ready",true,"used_bytes",used.get(),"max_bytes",maxBytes,"objects",index.size()));return;}
            if(!path.startsWith("/v1/objects/"))throw new ApiException(404,"NOT_FOUND","Unknown endpoint");
            String key=path.substring(12);ApiException.require(ManifestValidator.validKey(key),"Invalid object key");
            Object lock=locks[(key.hashCode()&0x7fffffff)%locks.length];
            if(method.equals("PUT")) {
                long length;try{length=Long.parseLong(ex.getRequestHeaders().getFirst("Content-Length"));}catch(Exception e){throw ApiException.bad("Content-Length required");}
                String hash=ex.getRequestHeaders().getFirst("X-Content-SHA256"),media=ex.getRequestHeaders().getFirst("Content-Type");
                var descriptor=new Artifact(key,length,hash,media);ManifestValidator.artifact(descriptor);
                // Reserve the space before reading the body; release it on every path that does not publish.
                // An identical replay of a published object needs no new space.
                var existing=index.get(key);
                long reserve=existing!=null && existing.descriptor().equals(descriptor)?0:length;
                if(used.addAndGet(reserve)>maxBytes && maxBytes>0 && reserve>0) {
                    used.addAndGet(-reserve);
                    throw new ApiException(507,"STORE_FULL","Artifact store is full: "+length+" bytes requested, "+(maxBytes-used.get())+" of "+maxBytes+" available");
                }
                boolean keep=false;
                Path temp=Files.createTempFile(data,"stage-",".tmp");
                try {
                    var digest=MessageDigest.getInstance("SHA-256");long read=0;
                    try(var out=Files.newOutputStream(temp)) {
                        byte[] b=new byte[65536];int n;
                        while((n=ex.getRequestBody().read(b))!=-1){read+=n;if(read>length||read>ManifestValidator.MAX_ARTIFACT)throw ApiException.bad("Length mismatch");digest.update(b,0,n);out.write(b,0,n);}
                    }
                    ApiException.require(read==length && HexFormat.of().formatHex(digest.digest()).equals(hash),"Length/hash mismatch");
                    int status;Artifact response;
                    synchronized(lock) {
                        var old=index.get(key);
                        if(old!=null) {
                            if(!old.descriptor().equals(descriptor))throw ApiException.conflict("Immutable object key already has different bytes or media type");
                            status=200;response=old.descriptor();
                        } else {
                            Path complete=data.resolve("object-"+UUID.randomUUID());Files.move(temp,complete);
                            index.put(key,new Stored(descriptor,complete));status=201;response=descriptor;keep=true;
                        }
                    }
                    HttpSupport.send(ex,status,response);
                } finally {
                    Files.deleteIfExists(temp);
                    if(!keep)used.addAndGet(-reserve);
                    else if(reserve==0)used.addAndGet(length);   // raced in as the first copy without a reservation
                }
            } else if(method.equals("DELETE")) {
                if(!key.startsWith("runs/"))throw new ApiException(403,"PROTECTED_OBJECT","Only attempt-scoped objects (runs/...) can be deleted");
                Stored removed;
                synchronized(lock){removed=index.remove(key);}
                if(removed==null)throw new ApiException(404,"OBJECT_NOT_FOUND","Object is not published");
                Files.deleteIfExists(removed.file());
                used.addAndGet(-removed.descriptor().length());
                HttpSupport.send(ex,200,Map.of("deleted",key,"length",removed.descriptor().length()));
            } else if(method.equals("GET")||method.equals("HEAD")) {
                var stored=index.get(key);if(stored==null)throw new ApiException(404,"OBJECT_NOT_FOUND","Object is not published");
                var a=stored.descriptor();ex.getResponseHeaders().set("Content-Type",a.media_type());ex.getResponseHeaders().set("Content-Length",""+a.length());ex.getResponseHeaders().set("X-Content-SHA256",a.sha256());
                if(method.equals("HEAD")){ex.sendResponseHeaders(200,-1);return;}
                ex.sendResponseHeaders(200,a.length()==0?-1:a.length());try(var in=Files.newInputStream(stored.file())){in.transferTo(ex.getResponseBody());}
            } else throw new ApiException(405,"METHOD_NOT_ALLOWED","PUT, HEAD, GET or DELETE required");
        });
    }
}
