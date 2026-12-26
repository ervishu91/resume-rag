package resume;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;

import static java.nio.file.StandardOpenOption.*;

/** Private, single-writer document store. Lucene is a recoverable search projection. */
final class Library implements Closeable {
    static final String MODEL = "all-minilm-l6-v2:384:v1";
    record Record(int schema, UUID id, long version, String name, String status,
                  List<ResumeIndex.Source> chunks, Extractor.Profile profile) {
        Record {
            if (schema != 1 || id == null || version < 1 || name == null || !"READY".equals(status)
                    || chunks == null || chunks.isEmpty() || chunks.size()>100
                    || chunks.stream().anyMatch(c -> !name.equals(c.file()) || c.page()<1 || c.text().isBlank())
                    || profile == null || profile.skills() == null)
                throw new IllegalArgumentException("Invalid stored resume record");
        }
        String revision() { return id + ":" + version; }
    }

    final Map<String,Record> records = new TreeMap<>();
    private final Path folder;
    private final ObjectMapper json;
    private final FSDirectory lockDir;
    private final Lock lock;

    static Path privateDir(Path path) throws IOException {
        Files.createDirectories(path);
        if (Files.isSymbolicLink(path)) throw new IOException("Data directory cannot be a symlink");
        return Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    }

    Library(Path path, ObjectMapper json) throws IOException {
        this.json = json;
        folder = privateDir(path.resolveSibling(path.getFileName()+".records"));
        lockDir = FSDirectory.open(folder);
        try { lock = lockDir.obtainLock("owner.lock"); }
        catch (IOException e) {
            lockDir.close();
            throw e;
        }
    }

    void load(Directory index) throws IOException {
        Path marker = folder.resolve("schema-v1");
        if (Files.notExists(marker)) {
            if (DirectoryReader.indexExists(index)) migrate(index);
            Files.writeString(marker,"1",CREATE_NEW);
            sync();
        }
        if (!"1".equals(Files.readString(marker))) throw new IOException("Unsupported library schema");
        try (var files = Files.newDirectoryStream(folder,"*.json")) {
            for (Path file : files) {
                Record record = json.readValue(file.toFile(),Record.class);
                if (!file.equals(path(record)) || records.put(record.name(),record)!=null)
                    throw new IOException("Inconsistent library records");
            }
        }
    }

    private void migrate(Directory index) throws IOException {
        try (var reader = DirectoryReader.open(index)) {
            Map<String,List<ResumeIndex.Source>> groups = new TreeMap<>();
            var metadata = reader.getIndexCommit().getUserData();
            if (metadata.containsKey("library.schema")) throw new IOException("Restore the records directory first");
            var fields = reader.storedFields();
            for (var hit : new IndexSearcher(reader).search(new MatchAllDocsQuery(),Math.max(1,reader.numDocs())).scoreDocs) {
                var doc = fields.document(hit.doc);
                String name = doc.get("file");
                groups.computeIfAbsent(name, key -> new ArrayList<>()).add(
                        new ResumeIndex.Source(name,Integer.parseInt(doc.get("page")),doc.get("text")));
            }
            for (var entry : groups.entrySet()) {
                String name = entry.getKey();
                String raw = metadata.get("profile:"+name);
                if (raw == null) throw new IOException("Legacy profile missing. Restore or re-upload from source.");
                // Stable IDs make an interrupted migration safe to retry.
                UUID id = UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                persist(new Record(1,id,1,name,"READY",entry.getValue(),json.readValue(raw,Extractor.Profile.class)));
            }
        }
    }

    private Path path(Record record) { return folder.resolve(record.id()+".json"); }

    private void sync() throws IOException {
        try (var dir = FileChannel.open(folder, READ)) { dir.force(true); }
    }

    private void persist(Record record) throws IOException {
        Path stage = Files.createTempFile(folder,"record-",".tmp");
        try {
            Files.write(stage,json.writeValueAsBytes(record));
            try (var file = FileChannel.open(stage,WRITE)) { file.force(true); }
            Files.move(stage,path(record),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            sync();
        } finally { Files.deleteIfExists(stage); }
    }

    void replace(Record record) throws IOException {
        persist(record);
        records.put(record.name(),record);
    }

    void remove(String name) throws IOException {
        var old = records.get(name);
        if (old == null) return;
        Files.delete(path(old));
        sync();
        records.remove(name);
    }

    boolean consistent(Directory index) throws IOException {
        if (!DirectoryReader.indexExists(index)) return records.isEmpty();
        try (var reader = DirectoryReader.open(index)) {
            if (!MODEL.equals(reader.getIndexCommit().getUserData().get("model"))) return false;
            Map<String,Integer> counts = new HashMap<>();
            for (var segment : reader.leaves()) {
                var leaf = segment.reader();
                var fields = leaf.storedFields();
                var live = leaf.getLiveDocs();
                var vectors = leaf.getFloatVectorValues("vector");
                for (int i=0; i<leaf.maxDoc(); i++) {
                    if (live!=null && !live.get(i)) continue;
                    if (vectors==null || vectors.dimension()!=384 || vectors.advance(i)!=i) return false;
                    var doc = fields.document(i);
                    var r = records.get(doc.get("file"));
                    if (r==null || !r.revision().equals(doc.get("revision"))) return false;
                    int n = counts.merge(r.name(),1,Integer::sum)-1;
                    if (n>=r.chunks().size()) return false;
                    var c = r.chunks().get(n);
                    if (!c.text().equals(doc.get("text")) || !String.valueOf(c.page()).equals(doc.get("page"))) return false;
                }
            }
            return records.values().stream().allMatch(r -> counts.getOrDefault(r.name(),0)==r.chunks().size());
        }
    }

    public void close() throws IOException {
        try { lock.close(); } finally { lockDir.close(); }
    }
}
