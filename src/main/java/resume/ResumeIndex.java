package resume;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;

class ResumeIndex implements Closeable {
    record Source(String file, int page, String text) {}
    private final Directory directory;
    private final AllMiniLmL6V2EmbeddingModel model = new AllMiniLmL6V2EmbeddingModel();

    private final int topK;
    private final float minCosine;

    private final Extractor extractor;
    private final Library library;
    private final int maxFiles;
    private boolean healthy = true;

    ResumeIndex(Path path, int topK, float minCosine, Extractor extractor) throws IOException {
        this(path,topK,minCosine,extractor,200,"serve");
    }

    ResumeIndex(Path path, int topK, float minCosine, Extractor extractor, int maxFiles, String mode) throws IOException {
        if (maxFiles<1 || maxFiles>10000 || !Set.of("check","rebuild","serve").contains(mode))
            throw new IllegalArgumentException("Invalid file limit or maintenance mode");
        this.maxFiles = maxFiles;
        if (topK < 1 || topK > 100 || !Float.isFinite(minCosine) || Math.abs(minCosine) > 1)
            throw new IllegalArgumentException("Expected top-k 1..100 and min-cosine -1..1");
        this.extractor = extractor;
        this.topK = topK;
        this.minCosine = minCosine;
        directory = FSDirectory.open(Library.privateDir(path));
        try { library = new Library(path,extractor.json()); }
        catch (IOException e) {
            directory.close();
            throw e;
        }
        try {
            library.load(directory);
            if (mode.equals("rebuild") || !library.consistent(directory)) {
                if (mode.equals("check")) throw new IOException("Inconsistent index. Run rebuild.");
                rebuild();
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private float[] vector(String text) {
        return model.embed(text).content().vector();
    }

    record UploadResult(String filename, int pages, int chunks, int embeddings, Extractor.Profile profile) {}

    synchronized UploadResult upload(String name, byte[] bytes) throws IOException {
        ensureHealthy();
        var old = library.records.get(name);
        if (old == null && library.records.size() >= maxFiles) throw new LimitExceeded();
        var parsed = parse(name, bytes, false);
        var chunks = parsed.chunks();
        var profile = extractor.extract(chunks.stream().map(Source::text).toList(), true);
        var record = new Library.Record(1, old==null ? UUID.randomUUID() : old.id(),
                old==null ? 1 : old.version()+1, name, "READY", chunks, profile);
        change(name,record);
        return new UploadResult(name, parsed.pages(), chunks.size(), chunks.size(), profile);
    }

    private List<Document> documents(Library.Record record) {
        List<Document> docs = new ArrayList<>();
        for (Source source : record.chunks()) {
            var doc = new Document();
            doc.add(new StringField("file", record.name(), Field.Store.YES));
            doc.add(new StoredField("revision",record.revision()));
            doc.add(new StoredField("page", source.page()));
            doc.add(new StoredField("text", source.text()));
            doc.add(new KnnFloatVectorField("vector", vector(source.text()), VectorSimilarityFunction.COSINE));
            docs.add(doc);
        }
        return docs;
    }

    private IndexWriter writer(boolean fresh) throws IOException {
        var config = new IndexWriterConfig().setCommitOnClose(false);
        if (fresh) config.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
        var writer = new IndexWriter(directory,config);
        writer.setLiveCommitData(Map.of("library.schema","1","model",Library.MODEL).entrySet());
        return writer;
    }

    private void rebuild() throws IOException {
        try (var writer = writer(true)) {
            for (var record : library.records.values()) writer.addDocuments(documents(record));
            writer.commit();
        }
        if (!library.consistent(directory)) throw new IOException("Index verification failed");
    }

    private void ensureHealthy() throws IOException {
        if (!healthy) throw new IOException("Restart to reconcile library");
    }

    private void change(String name, Library.Record record) throws IOException {
        try (var writer = writer(false)) {
            var term = new Term("file",name);
            if (record == null) writer.deleteDocuments(term);
            else writer.updateDocuments(term,documents(record));
            writer.prepareCommit();
            // The atomic record rename is authoritative. A crash before commit is repaired at startup.
            healthy = false;
            if (record == null) library.remove(name);
            else library.replace(record);
            writer.commit();
            healthy = true;
        }
    }

    private record Parsed(int pages, List<Source> chunks) {}

    private static Parsed parse(String name, byte[] bytes, boolean plainText) throws IOException {
        List<Source> chunks = new ArrayList<>();
        int pages = 1;
        if (plainText) {
            try {
                String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                if (text.length()>60000 || text.startsWith("%PDF-") ||
                        text.chars().anyMatch(c -> Character.isISOControl(c) && !Character.isWhitespace(c)))
                    throw new IllegalArgumentException("Invalid or oversized text.");
                addChunks(chunks,name,1,text);
            } catch (java.nio.charset.CharacterCodingException e) {
                throw new IllegalArgumentException("Use UTF-8 text.");
            }
        } else {
            var texts = PdfWorker.extract(bytes);
            pages = texts.size();
            for (int i=0;i<pages;i++) addChunks(chunks,name,i+1,texts.get(i));
        }
        if (chunks.isEmpty()) throw new IllegalArgumentException("No text found. Run OCR on scanned PDFs first.");
        return new Parsed(pages, chunks);
    }

    private static void addChunks(List<Source> chunks, String name, int page, String raw) {
        String text = raw.strip().replaceAll("\\s+", " ");
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + 600, text.length());
            if (end < text.length()) {
                int space = text.lastIndexOf(' ', end);
                if (space > start + 400) end = space;
            }
            chunks.add(new Source(name, page, text.substring(start, end)));
            if (chunks.size() > 100) throw new IllegalArgumentException("Document too long.");
            if (end == text.length()) break;
            start = end - 90;
        }
    }

    synchronized List<JobMatcher.Result> matchJob(byte[] bytes, boolean plainText) throws IOException {
        var chunks = parse("", bytes, plainText).chunks();
        if (!DirectoryReader.indexExists(directory)) return List.of();
        var profiles = profiles();
        if (profiles.isEmpty()) return List.of();
        var job = extractor.extract(chunks.stream().map(Source::text).toList(), false);
        try (var reader = DirectoryReader.open(directory)) {
            var queries = chunks.stream().map(chunk -> vector(chunk.text())).toList();
            return JobMatcher.rank(reader, queries, job.skills(), profiles);
        }
    }

    synchronized Map<String, Extractor.Profile> profiles() throws IOException {
        ensureHealthy();
        Map<String,Extractor.Profile> result = new TreeMap<>();
        library.records.forEach((name,record) -> result.put(name,record.profile()));
        return result;
    }

    record Match(String file, int page, String text, float cosine) {}
    record Search(List<Match> sources, int indexedChunks, int topK, float minCosine,
                  double embeddingMs, double searchMs) {}

    static double elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000.0;
    }

    synchronized Search search(String question) throws IOException {
        ensureHealthy();
        long start = System.nanoTime();
        if (!DirectoryReader.indexExists(directory))
            return new Search(List.of(), 0, topK, minCosine, 0, elapsed(start));
        try (var reader = DirectoryReader.open(directory)) {
            if (reader.numDocs() == 0)
                return new Search(List.of(), 0, topK, minCosine, 0, elapsed(start));
            long embeddingStart = System.nanoTime();
            float[] query = vector(question);
            double embeddingMs = elapsed(embeddingStart);
            var searcher = new IndexSearcher(reader);
            var hits = searcher.search(new KnnFloatVectorQuery("vector", query, topK), topK);
            List<Match> results = new ArrayList<>();
            for (var hit : hits.scoreDocs) {
                // Lucene's COSINE score is (1 + cosine similarity) / 2.
                float cosine = 2 * hit.score - 1;
                if (cosine < minCosine) continue;
                var doc = searcher.storedFields().document(hit.doc);
                results.add(new Match(doc.get("file"), Integer.parseInt(doc.get("page")), doc.get("text"), cosine));
            }
            return new Search(results, reader.numDocs(), topK, minCosine, embeddingMs, elapsed(start) - embeddingMs);
        }
    }

    synchronized Set<String> files() throws IOException {
        ensureHealthy();
        return new TreeSet<>(library.records.keySet());
    }

    synchronized void remove(String name) throws IOException {
        ensureHealthy();
        if (library.records.containsKey(name)) change(name,null);
    }

    public void close() throws IOException {
        try { directory.close(); } finally { library.close(); }
    }
}
