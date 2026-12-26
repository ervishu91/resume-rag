package resume;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.encryption.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;

import static org.junit.jupiter.api.Assertions.*;

class LocalSafetyTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();

    private Extractor fake(String result) {
        return new Extractor(new Codex() {
            @Override String ask(String prompt) { return result; }
        },json);
    }

    private ResumeIndex open(String mode) throws IOException {
        return new ResumeIndex(root.resolve("index"),4,-1,fake("{\"skills\":[\"Java\"]}"),1,mode);
    }

    private int request(LocalSecurity filter,String token,String origin) throws Exception {
        var req = new MockHttpServletRequest("DELETE","/api/files");
        req.addHeader("Host","localhost:8081");
        req.addHeader("X-Resume-App","1");
        req.addHeader("Authorization","Bearer "+token);
        if (origin!=null) req.addHeader("Origin",origin);
        var res = new MockHttpServletResponse();
        filter.doFilter(req,res,new MockFilterChain());
        assertEquals("no-store",res.getHeader("Cache-Control"));
        return res.getStatus();
    }

    @Test void bearerOriginAndLimits() throws Exception {
        var filter = new LocalSecurity(root,1,1,"127.0.0.1",true);
        String token=Files.readString(root.resolve("owner.token")).strip();
        assertEquals(401,request(filter,"bad",null));
        assertEquals(403,request(filter,token,"https://elsewhere.invalid"));
        assertEquals(200,request(filter,token,"https://localhost:8081"));
        assertEquals(429,request(filter,token,null));
        assertThrows(IllegalStateException.class,()->new LocalSecurity(root,1,1,"0.0.0.0",true));
        assertThrows(IllegalStateException.class,()->new LocalSecurity(root,1,1,"127.0.0.1",false));
    }

    @Test void unsafeDocumentsAndProviderOutput() throws Exception {
        try (var index=open("serve")) {
            var controller = new Assistant(index,new Codex(),json);
            assertThrows(IllegalArgumentException.class,()->controller.uploadResume(
                    new MockMultipartFile("file","doc.pdf","text/plain",new byte[]{1})));
            assertThrows(IllegalArgumentException.class,()->controller.match(
                    new MockMultipartFile("file","jd.txt","application/pdf",new byte[]{1})));
            assertThrows(IllegalArgumentException.class,()->index.upload("x.pdf","bad".getBytes()));
            assertThrows(IllegalArgumentException.class,()->index.matchJob(new byte[]{(byte)0xff},true));
            try (var doc = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
                doc.addPage(new PDPage());
                doc.protect(new StandardProtectionPolicy("test-owner","",new AccessPermission()));
                doc.save(bytes);
                assertThrows(IllegalArgumentException.class,()->PdfWorker.extract(bytes.toByteArray()));
            }
            assertTrue(index.files().isEmpty());
        }
        assertThrows(IOException.class,()->fake("{\"skills\":[],\"extra\":true}").extract(List.of("text"),true));
        assertThrows(IOException.class,()->fake("{\"skills\":[]} {}").extract(List.of("text"),true));
        assertThrows(IOException.class,()->Assistant.validateCitations("Invalid [3]",2));
        assertThrows(IOException.class,()->Assistant.validateCitations("Invented",2));
        Assistant.validateCitations("Supported [1]",1);
    }

    @Test void legacyMigrationReplacementAndRestartRepair() throws Exception {
        try (var dir = FSDirectory.open(root.resolve("index")); var writer = new IndexWriter(dir,new IndexWriterConfig())) {
            var doc = new Document();
            doc.add(new StringField("file","old.pdf",Field.Store.YES));
            doc.add(new StoredField("text","Previous"));
            doc.add(new StoredField("page",1));
            writer.addDocument(doc);
            writer.setLiveCommitData(Map.of("profile:old.pdf","{\"skills\":[]}").entrySet());
        }
        try (var index=open("serve")) {
            assertEquals("Previous",index.search("Previous").sources().getFirst().text());
            assertThrows(LockObtainFailedException.class,()->open("serve"));
            assertThrows(LimitExceeded.class,()->index.upload("another.pdf",new byte[0]));
            index.upload("old.pdf",new AssistantTest().pdf("Java"));
        }
        // Simulate interruption after the source record commits and before Lucene commits.
        try (var dir = FSDirectory.open(root.resolve("index")); var writer = new IndexWriter(dir,new IndexWriterConfig())) {
            writer.deleteAll();
        }
        assertThrows(IOException.class,()->open("check"));
        try (var repaired=open("rebuild")) {
            assertEquals("Java",repaired.search("Java").sources().getFirst().text());
        }
        try (var verified=open("check")) { assertEquals(Set.of("old.pdf"),verified.files()); }
        try (var files=Files.newDirectoryStream(root.resolve("index.records"),"*.json")) {
            Files.delete(files.iterator().next());
        }
        assertThrows(IOException.class,()->open("check"));
        try (var recovered=open("serve")) {
            assertTrue(recovered.search("Java").sources().isEmpty());
        }
    }
}
