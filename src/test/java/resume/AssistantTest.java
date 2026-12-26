package resume;

import java.io.*;
import java.nio.file.Path;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AssistantTest {
    @TempDir Path root;
    Path path;
    @BeforeEach void initializePath() { path = root.resolve("index"); }
    private final Extractor extractor = new Extractor(new Codex() {
        String ask(String prompt) throws IOException {
            var skills = new java.util.ArrayList<String>();
            if (prompt.contains("AWS") || prompt.contains("Amazon Web Services")) skills.add("AWS");
            if (prompt.contains("Java Spring")) skills.add("Java");
            if (prompt.contains("Temporal")) skills.add("Temporal");
            return new ObjectMapper().writeValueAsString(java.util.Map.of("skills", skills, "name", "Test Person",
                    "email", "user@example.org", "phone", "555-0100"));
        }
    }, new ObjectMapper());

    @Test void profileLifecycle() throws Exception {
        try (var index = new ResumeIndex(path, 4, -1, extractor)) {
            var saved = index.upload("test.pdf", pdf("Test Person user@example.org 555-0100 Temporal"));
            assertEquals("Test Person", saved.profile().name());
            assertEquals("555-0100", saved.profile().phone());
        }
        try (var index = new ResumeIndex(path, 4, -1, extractor)) {
            var row = index.matchJob("Temporal AWS".getBytes(), true).getFirst();
            assertEquals("user@example.org", row.email());
            assertEquals(50.0, row.skillMatchPercentage());
            assertEquals(java.util.Set.of("AWS"), row.missingSkills());
            assertEquals(java.util.Set.of("Temporal"), row.matchingSkills());
            index.upload("test.pdf", pdf("AWS"));
            assertNull(index.profiles().get("test.pdf").email());
            assertNull(index.matchJob("No requirements".getBytes(), true).getFirst().skillMatchPercentage());
            index.remove("test.pdf");
            assertTrue(index.profiles().isEmpty());
        }
    }

    byte[] pdf(String text) throws IOException {
        try (var pdf = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var out = new PDPageContentStream(pdf, page)) {
                out.beginText();
                out.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                out.newLineAtOffset(50, 600);
                out.showText(text);
                out.endText();
            }
            pdf.save(bytes);
            return bytes.toByteArray();
        }
    }

    @Test void hybridScore() {
        assertEquals(0, JobMatcher.score(-1,0,1));
        assertEquals(1, JobMatcher.score(1,1,1));
        assertEquals(.625, JobMatcher.score(.5,1,2));
        assertEquals(.75, JobMatcher.score(.5,0,0));
        assertTrue(JobMatcher.score(.35,3,3) > JobMatcher.score(.8,1,3));
    }

    @Test void transientJobRanking() throws Exception {
        try (var index = new ResumeIndex(path, 1, 1, extractor)) {
            var mvc = MockMvcBuilders.standaloneSetup(new Assistant(index, new Codex(), new ObjectMapper())).build();
            String jd = "Java Spring Boot and Amazon Web Services";
            index.upload("a.pdf", pdf("JavaScript CSS"));
            index.upload("b.pdf", pdf(jd));
            index.upload("c.pdf", pdf("AWS"));
            index.upload("deleted.pdf", pdf(jd));
            index.remove("deleted.pdf");
            var before = index.files();
            mvc.perform(multipart("/api/jobs/match").file(new org.springframework.mock.web.MockMultipartFile(
                    "file", "job.pdf", "application/pdf", pdf(jd))))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].filename").value("b.pdf"))
                .andExpect(jsonPath("$[0].semanticSimilarity").isNumber());
            var rows = index.matchJob(jd.getBytes(), true);
            assertTrue(rows.get(1).score() >= rows.get(2).score());
            assertTrue(rows.stream().filter(r -> r.filename().equals("a.pdf")).findFirst().orElseThrow().matchingSkills().isEmpty());
            assertEquals(java.util.Set.of("AWS"), rows.stream().filter(r -> r.filename().equals("c.pdf")).findFirst().orElseThrow().matchingSkills());
            assertThrows(IllegalArgumentException.class, () -> index.matchJob(new byte[0], true));
            assertEquals(before, index.files());
            assertEquals(3, index.search(jd).indexedChunks());
        }
    }

    @Test void synchronousUpload() throws Exception {
        try (var index = new ResumeIndex(path, 4, -1, extractor)) {
            var controller = new Assistant(index, new Codex(), new ObjectMapper());
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            var resume = pdf("Java ".repeat(150));
            mvc.perform(multipart("/api/resumes").file(new org.springframework.mock.web.MockMultipartFile(
                    "file", "demo.pdf", "application/pdf", resume)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("demo.pdf"))
                .andExpect(jsonPath("$.pages").value(1))
                .andExpect(jsonPath("$.chunks").value(2))
                .andExpect(jsonPath("$.embeddings").value(2));
            assertEquals(2, index.search("Java").sources().size());
            mvc.perform(multipart("/api/resumes").file(new org.springframework.mock.web.MockMultipartFile(
                    "file", "demo.pdf", "application/pdf", new byte[0])))
                .andExpect(status().isBadRequest());
        }
        try (var reopened = new ResumeIndex(path, 4, -1, extractor)) {
            assertEquals(2, reopened.search("Java").sources().size());
        }
    }

    @Test void retrievalLimitsAndDiagnostics() throws Exception {
        var fake = new Codex() {
            String ask(String prompt) { throw new AssertionError("Unexpected model call"); }
        };
        try (var index = new ResumeIndex(path, 1, -1, extractor)) {
            index.upload("a.pdf", pdf("Java backend developer"));
            index.upload("b.pdf", pdf("Graphic designer"));
            var search = index.search("Java backend developer");
            assertEquals(2, search.indexedChunks());
            assertEquals(1, search.sources().size());
            assertEquals("a.pdf", search.sources().getFirst().file());
            assertEquals(1, search.sources().getFirst().cosine(), 0.001);
        }
        try (var index = new ResumeIndex(path, 4, 0.99f, extractor)) {
            var app = new Assistant(index, fake, new ObjectMapper());
            var reply = app.ask(new Assistant.Question("Quantum mechanics", "resume"));
            assertTrue(reply.sources().isEmpty());
            assertEquals(2, reply.diagnostics().indexedChunks());
            assertEquals(0, reply.diagnostics().llmMs());
            assertTrue(reply.diagnostics().embeddingMs() > 0);
            assertTrue(reply.diagnostics().searchMs() > 0);
            assertTrue(reply.answer().contains("threshold"));
        }
    }

    @Test void persistenceAndRouting() throws Exception {
        try (var index = new ResumeIndex(path, 4, -1, extractor)) {
            assertThrows(IllegalArgumentException.class, () -> index.upload("bad.pdf", new byte[0]));
            index.upload("sample.pdf", pdf("Previous draft"));
            index.upload("sample.pdf", pdf("Developed Java services at ExampleCorp."));
        }
        try (var index = new ResumeIndex(path, 4, -1, extractor)) {
            var fake = new Codex() {
                String ask(String prompt) {
                    if (prompt.contains("excerpts")) {
                        assertTrue(prompt.contains("ExampleCorp"));
                        return "Java [1]";
                    }
                    assertFalse(prompt.contains("ExampleCorp"));
                    return prompt.contains("my skills") ? "NEED_RESUME" : "General response";
                }
            };
            var app = new Assistant(index, fake, new ObjectMapper());
            var reply = app.ask(new Assistant.Question("my skills","auto"));
            assertEquals(1, reply.sources().size());
            assertEquals("needs_resume", reply.diagnostics().decision());
            assertEquals(1, reply.diagnostics().selectedChunks());
            assertEquals("General", app.ask(new Assistant.Question("What is Java?","auto")).route());
            index.remove("sample.pdf");
            assertTrue(index.search("Java").sources().isEmpty());
        }
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="live", matches="true")
    void live() throws Exception {
        try (var index = new ResumeIndex(path, 4, -1, extractor)) {
            index.upload("demo.pdf", pdf("Developed Java services at ExampleCorp."));
            var app = new Assistant(index, new Codex(), new ObjectMapper());
            var result = app.ask(new Assistant.Question("Which company did I work at on my resume?", "auto"));
            assertEquals("Resume", result.route());
            assertTrue(result.answer().contains("ExampleCorp"));
            assertEquals("General", app.ask(new Assistant.Question("What is a Java interface?", "auto")).route());
        }
    }
}
