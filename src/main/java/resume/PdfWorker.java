package resume;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.*;
import org.apache.pdfbox.text.PDFTextStripper;

/** One PDF per child JVM. No user paths, environment secrets or original files are passed. */
public final class PdfWorker {
    private static final int MAX_TEXT=60000;
    private static final Set<String> BLOCKED = Set.of("JS","JavaScript","Launch","EmbeddedFiles","EmbeddedFile",
            "RichMedia","XFA","AA","SubmitForm","ImportData","GoToR","GoToE");

    public static void main(String[] args) {
        var output = new DataOutputStream(System.out);
        System.setOut(System.err);
        try (var pdf = Loader.loadPDF(System.in.readNBytes(5242881))) {
            int pages=pdf.getNumberOfPages();
            if (pdf.isEncrypted() || pages<1 || pages>12) throw new IOException();
            var root = pdf.getDocument();
            if (root.getXrefTable().size()>20000) throw new IOException();
            Set<COSBase> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            scan(root.getTrailer(),visited);
            for (var key : new ArrayList<>(root.getXrefTable().keySet())) scan(root.getObjectFromPool(key),visited);
            var reader = new PDFTextStripper();
            reader.setSortByPosition(true);
            output.writeInt(pages);
            int remaining=MAX_TEXT;
            for (int page=1;page<=pages;page++) {
                reader.setStartPage(page);
                reader.setEndPage(page);
                String text=reader.getText(pdf);
                remaining-=text.length();
                if (remaining<0) throw new IOException();
                output.writeUTF(text);
            }
            output.flush();
        } catch (Exception invalid) { System.exit(2); }
    }

    private static void scan(COSBase value, Set<COSBase> visited) throws IOException {
        if (value==null || !visited.add(value)) return;
        if (visited.size()>200000) throw new IOException();
        if (value instanceof COSObject obj) scan(obj.getObject(),visited);
        else if (value instanceof COSArray array) {
            for (var child : array) scan(child,visited);
        } else if (value instanceof COSDictionary dict) {
            for (var entry : dict.entrySet()) {
                scan(entry.getKey(),visited);
                scan(entry.getValue(),visited);
            }
        } else if (value instanceof COSName name && BLOCKED.contains(name.getName())) throw new IOException();
    }

    static List<String> extract(byte[] bytes) throws IOException {
        if (bytes.length>5242880 || bytes.length<5 || bytes[0]!='%' || bytes[1]!='P' ||
                bytes[2]!='D' || bytes[3]!='F' || bytes[4]!='-') throw new IllegalArgumentException("Invalid PDF signature.");
        String cp=System.getProperty("java.class.path");
        boolean packaged=PdfWorker.class.getResource("PdfWorker.class").toString().contains("BOOT-INF");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx96m","-XX:MaxDirectMemorySize=24m","-XX:MaxMetaspaceSize=96m","-XX:+ExitOnOutOfMemoryError",
                "-XX:ActiveProcessorCount=1","-Djava.awt.headless=true","-Dloader.main=resume.PdfWorker","-cp",cp,
                packaged ? "org.springframework.boot.loader.launch.PropertiesLauncher" : "resume.PdfWorker");
        builder.environment().clear();
        var process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        FutureTask<List<String>> io = new FutureTask<>(() -> {
            try (var in = process.getOutputStream()) { in.write(bytes); }
            try (var out = new DataInputStream(process.getInputStream())) {
                int count=out.readInt();
                if (count<1 || count>12) throw new IOException();
                List<String> pages = new ArrayList<>();
                for (int i=0;i<count;i++) pages.add(out.readUTF());
                if (process.waitFor()!=0) throw new IOException();
                return pages;
            }
        });
        Thread.startVirtualThread(io);
        try {
            return io.get(15,TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalArgumentException("Use an unlocked, passive PDF up to 12 pages within parsing limits.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("PDF processing cancelled");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            io.cancel(true);
        }
    }
}
