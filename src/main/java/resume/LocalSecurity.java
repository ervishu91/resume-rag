package resume;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
final class LocalSecurity extends OncePerRequestFilter {
    private static final org.slf4j.Logger AUDIT = LoggerFactory.getLogger("resume.audit");
    private final byte[] authorization;
    private final Budget requests;
    private final Budget uploads;

    LocalSecurity(@Value("${resume.data-dir}") Path home,
                  @Value("${resume.requests-per-minute}") int rpm,
                  @Value("${resume.uploads-per-hour}") int uploadsPerHour,
                  @Value("${server.address}") String address,
                  @Value("${server.ssl.enabled:false}") boolean tls) throws IOException {
        if (!address.equals("127.0.0.1") || !tls || !home.isAbsolute())
            throw new IllegalStateException("Require HTTPS, IPv4 loopback and absolute data directory");
        authorization = ("Bearer "+secret(home.resolve("owner.token"))).getBytes(UTF_8);
        requests = new Budget(rpm,Duration.ofMinutes(1));
        uploads = new Budget(uploadsPerHour,Duration.ofHours(1));
    }

    private static String secret(Path file) throws IOException {
        var ownerOnly = PosixFilePermissions.fromString("rw-------");
        if (Files.notExists(file)) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            Files.createFile(file,PosixFilePermissions.asFileAttribute(ownerOnly));
            Files.writeString(file,HexFormat.of().formatHex(random)+"\n");
        }
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !Files.getPosixFilePermissions(file).equals(ownerOnly))
            throw new IOException("Secret files must be private regular files (0600)");
        String value = Files.readString(file).strip();
        if (!value.matches("[a-f0-9]{64}")) throw new IOException("Invalid local secret");
        return value;
    }

    static Map<String,Object> settings(Path home) throws Exception {
        if (!home.isAbsolute() || home.getParent()==null) throw new IOException("Use an absolute dedicated data directory");
        home = home.normalize();
        if (home.getParent()==null || home.equals(Path.of(System.getProperty("user.home"))) ||
                home.equals(Path.of("").toAbsolutePath()) || home.equals(Path.of(System.getProperty("java.io.tmpdir")).normalize()))
            throw new IOException("Choose a dedicated application data directory");
        Library.privateDir(home);
        String password = secret(home.resolve("tls.password"));
        Path store = home.resolve("local.p12");
        if (Files.notExists(store)) {
            keytool(password,"-genkeypair","-alias","local","-keyalg","RSA","-keysize","3072",
                    "-dname","CN=localhost","-ext","SAN=dns:localhost,ip:127.0.0.1",
                    "-validity","365","-storetype","PKCS12","-keystore",store.toString());
            Files.setPosixFilePermissions(store,PosixFilePermissions.fromString("rw-------"));
        }
        if (Files.notExists(home.resolve("localhost.pem")))
            keytool(password,"-exportcert","-alias","local","-rfc","-keystore",store.toString(),
                    "-file",home.resolve("localhost.pem").toString());
        return Map.of("resume.data-dir",home.toString(),"server.ssl.enabled",true,
                "server.ssl.key-store",store.toUri().toString(),"server.ssl.key-store-password",password,
                "server.ssl.key-store-type","PKCS12");
    }

    private static void keytool(String password, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","keytool").toString()));
        command.addAll(List.of(args));
        command.addAll(List.of("-storepass:env","STORE_PASSWORD"));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("STORE_PASSWORD",password);
        var child = builder.start();
        if (!child.waitFor(30,TimeUnit.SECONDS) || child.exitValue()!=0) {
            child.destroyForcibly();
            throw new IOException("Could not initialize local TLS material");
        }
    }

    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws ServletException,IOException {
        res.setHeader("Cache-Control","no-store");
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        String uri = req.getRequestURI();
        if (req.getMethod().equals("GET") && Set.of("/","/index.html","/app.js","/favicon.ico").contains(uri)) {
            chain.doFilter(req,res);
            return;
        }
        String endpoint = Set.of("/api/files","/api/resumes","/api/jobs/match","/api/ask").contains(uri) ? uri : "other";
        String method = Set.of("GET","POST","DELETE").contains(req.getMethod()) ? req.getMethod() : "other";
        boolean owner = MessageDigest.isEqual(authorization,Objects.toString(req.getHeader("Authorization"),"").getBytes(UTF_8));
        var id = UUID.randomUUID();
        res.setHeader("X-Request-ID",id.toString());
        int status = 500;
        try {
            if (!owner) {
                res.setHeader("WWW-Authenticate","Bearer");
                res.setStatus(401);
            } else if (!sameOrigin(req)) res.setStatus(403);
            else if (!requests.take() || (method.equals("POST") && !endpoint.equals("/api/ask") && !uploads.take())) {
                res.setStatus(429);
            } else if (endpoint.equals("/api/ask") && (req.getContentLengthLong()<0 || req.getContentLengthLong()>16384)) {
                res.setStatus(413);
            } else chain.doFilter(req,res);
            status = res.getStatus();
        } finally {
            AUDIT.info("event=api requestId={} actor={} method={} endpoint={} status={}",id,owner?"owner":"anonymous",method,endpoint,status);
        }
    }

    private static boolean sameOrigin(HttpServletRequest req) {
        String site = req.getHeader("Sec-Fetch-Site");
        String origin = req.getHeader("Origin");
        return (site==null || site.equals("same-origin")) &&
                (origin==null || origin.equals("https://"+req.getHeader("Host")));
    }

    static final class Budget {
        private final int limit;
        private final long window;
        private long started = System.nanoTime();
        private int used;

        Budget(int limit,Duration duration) {
            if (limit<1 || limit>100000) throw new IllegalArgumentException("Unsafe quota");
            this.limit=limit;
            window=duration.toNanos();
        }

        synchronized boolean take() {
            if (System.nanoTime()-started>=window) {
                started=System.nanoTime();
                used=0;
            }
            if (used>=limit) return false;
            used++;
            return true;
        }
    }
}
