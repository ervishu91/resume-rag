package resume;

import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;
import java.security.MessageDigest;

record EvalReport(String mode, int topK, float minCosine, Map<String,Double> metrics,
                  List<Object> cases, Path fixtures) {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static String escape(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }
    private String datasetId() throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        for (String file : List.of("resumes.json","jobs.json","questions.json"))
            digest.update(Files.readAllBytes(fixtures.resolve(file)));
        return HexFormat.of().formatHex(digest.digest());
    }

    List<String> write(String error) throws Exception {
        Path output = Files.createDirectories(Path.of("target/evaluation-reports",mode));
        String dataset = datasetId();
        List<String> failures = new ArrayList<>();
        if (error != null) failures.add(error);
        Path baseline = Path.of("eval-baselines",mode+".json");
        JsonNode previous = JSON.createObjectNode();
        if (Boolean.getBoolean("compareBaseline")) {
            if (!Files.exists(baseline)) failures.add("Missing baseline "+baseline);
            else {
                var saved = JSON.readTree(baseline.toFile());
                if (!dataset.equals(saved.path("dataset").asText()) || !mode.equals(saved.path("mode").asText())
                        || !saved.path("failures").isEmpty() || !saved.path("metrics").isObject() || saved.path("metrics").isEmpty())
                    failures.add("Invalid baseline or different dataset");
                else previous = saved.get("metrics");
            }
        }
        var targets = JSON.readTree(fixtures.resolve("targets.json").toFile());
        var rows = new StringBuilder();
        for (var entry : metrics.entrySet()) {
            String key = entry.getKey();
            double value = entry.getValue();
            boolean below = targets.has(key) && (key.equals("hallucinationRate")
                    ? value > targets.get(key).asDouble() : value < targets.get(key).asDouble());
            boolean regression = previous.has(key) && EvalMetrics.regressed(key,value,previous.get(key).asDouble());
            if (!Double.isFinite(value)) failures.add("Undefined "+key);
            if (regression) failures.add("Regression: "+key);
            if (below && Boolean.getBoolean("eval.strict")) failures.add("Target missed: "+key);
            if (!previous.isEmpty() && !previous.path(key).isNumber()) failures.add("Baseline missing "+key);
            rows.append("<tr><td>").append(key).append("<td>").append("%.4f".formatted(value))
                .append("<td>").append(targets.path(key).asText("—")).append("<td>")
                .append(previous.path(key).asText("—")).append("<td>")
                .append(regression ? "Regression" : below ? "Below target" : targets.has(key) ? "Met" : "Measured");
        }
        var summary = Map.of("mode",mode,"dataset",dataset,"topK",topK,"minCosine",minCosine,
                "metrics",metrics,"failures",failures,"timestamp",java.time.Instant.now().toString());
        JSON.writeValue(output.resolve("summary.json").toFile(), summary);
        JSON.writeValue(output.resolve("failures.json").toFile(), failures);
        JSON.writeValue(output.resolve("cases.json").toFile(),cases);
        StringBuilder details = new StringBuilder();
        for (Object item : cases) {
            JsonNode node = JSON.valueToTree(item);
            String title = node.has("job") ? node.at("/job/text").asText()+" · NDCG@5 (cosine → hybrid) "+"%.3f → %.3f".formatted(node.path("semanticNdcgAt5").asDouble(), node.path("ndcgAt5").asDouble()) :
                    node.has("query") ? (node.at("/judge/faithful").asBoolean() && node.at("/judge/relevant").asBoolean() ? "Answer · " : "Review · ")+node.at("/query/question").asText() :
                    node.has("retrieval") ? (node.path("hit").asBoolean() ? "Hit · " : "Miss · ")+node.at("/retrieval/question").asText() :
                    "Extraction · "+node.at("/expected/file").asText();
            details.append("<details><summary>").append(escape(title)).append("</summary><pre>")
                .append(escape(JSON.writeValueAsString(item))).append("</pre></details>");
        }
        Files.writeString(output.resolve("results.html"),"""
                <!doctype html><meta charset=utf-8><title>Resume evaluation</title>
                <style>body{max-width:960px;margin:4em auto;padding:0 1em;font:16px/1.6 system-ui;color:#153744}
                table{width:100%%;text-align:left;border-collapse:collapse}td,th,details{padding:8px;border-bottom:1px solid #ccc}
                th{background:#def2ec}summary{cursor:pointer}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style>
                <h1>Resume evaluation · %s</h1><p>Top K %d · Minimum cosine %.2f · %s</p>
                <p>Scores range from 0 to 1 except latency in milliseconds. Lower hallucination rate is better.</p>
                <table><tr><th>Metric<th>Current<th>Target<th>Baseline<th>Status%s</table>
                <h2>Cases</h2>%s
                """.formatted(mode,topK,minCosine,failures.isEmpty()?"No gate failures":escape(failures.toString()),rows,details));
        System.out.println(output+" "+metrics);
        return failures;
    }
}
