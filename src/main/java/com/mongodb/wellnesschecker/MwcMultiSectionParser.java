package com.mongodb.wellnesschecker;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.io.FilenameUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.ClassPathXmlApplicationContext;

import com.mongodb.getmongodata.HtmlPrinter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Parser for mongoWellnessChecker output files that contain multiple sections
 * separated by *** headers like:
 *
 *   ********************************
 *   Report for readPreference=secondary&readPreferenceTags=nodeType:ELECTABLE
 *   ********************************
 *   [ ... JSON array ... ]
 *
 * Stats are accumulated and reported broken down by node type.
 */
public class MwcMultiSectionParser {

    private static final Logger logger = LoggerFactory.getLogger(MwcMultiSectionParser.class);

    private static final Pattern SECTION_HEADER_PATTERN =
            Pattern.compile("Report for readPreference=([^\\s]+)");

    private static final String STAR_LINE = "********************************";

    protected static final ApplicationContext applicationContext =
            new ClassPathXmlApplicationContext("/spring.xml");

    private final ObjectMapper objectMapper = new ObjectMapper();

    // nodeType -> subsection -> list of output objects
    private final Map<String, Map<String, List<Map<String, Object>>>> statsByNodeType =
            new LinkedHashMap<>();

    public static boolean isMultiSectionFormat(File file) throws IOException {
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String firstLine = reader.readLine();
            return firstLine != null && firstLine.trim().equals(STAR_LINE);
        }
    }

    public void parse(File file) throws IOException {
        String content = readFile(file);
        List<Section> sections = splitSections(content);

        if (sections.isEmpty()) {
            logger.warn("No sections found in {}", file.getName());
            return;
        }

        for (Section section : sections) {
            processSection(section);
        }

        printReport(file);
    }

    private String readFile(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private List<Section> splitSections(String content) {
        List<Section> sections = new ArrayList<>();
        String[] lines = content.split("\n");

        String currentNodeType = null;
        StringBuilder currentJson = new StringBuilder();
        boolean inSection = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals(STAR_LINE)) {
                // Peek at next line to see if it's a section header
                if (i + 1 < lines.length) {
                    Matcher m = SECTION_HEADER_PATTERN.matcher(lines[i + 1]);
                    if (m.find()) {
                        // Save previous section if any
                        if (currentNodeType != null && currentJson.length() > 0) {
                            sections.add(new Section(currentNodeType, currentJson.toString().trim()));
                        }
                        currentNodeType = extractNodeType(lines[i + 1]);
                        currentJson = new StringBuilder();
                        inSection = false;
                        i += 2; // skip header line and closing *** line
                        continue;
                    }
                }
            }
            if (currentNodeType != null) {
                currentJson.append(line).append('\n');
            }
        }

        // Save last section
        if (currentNodeType != null && currentJson.length() > 0) {
            sections.add(new Section(currentNodeType, currentJson.toString().trim()));
        }

        return sections;
    }

    private String extractNodeType(String headerLine) {
        // "Report for readPreference=secondary&readPreferenceTags=nodeType:ELECTABLE"
        // "Report for readPreference=primary"
        // "Report for readPreference=secondary&readPreferenceTags=nodeType:ANALYTICS"
        if (headerLine.contains("nodeType:")) {
            int idx = headerLine.indexOf("nodeType:");
            return headerLine.substring(idx + "nodeType:".length()).trim();
        }
        if (headerLine.contains("readPreference=primary")) {
            return "PRIMARY";
        }
        // Fallback: use the full readPreference value
        Matcher m = SECTION_HEADER_PATTERN.matcher(headerLine);
        if (m.find()) {
            return m.group(1);
        }
        return "UNKNOWN";
    }

    private void processSection(Section section) {
        String jsonText = section.jsonText;

        // Find the start and end of the JSON array
        int start = jsonText.indexOf('[');
        int end = jsonText.lastIndexOf(']');
        if (start == -1 || end == -1) {
            logger.warn("No JSON array found in section for nodeType={}", section.nodeType);
            return;
        }

        String jsonArray = jsonText.substring(start, end + 1);
        List<Map<String, Object>> stanzas;
        try {
            stanzas = objectMapper.readValue(jsonArray, new TypeReference<List<Map<String, Object>>>() {});
        } catch (IOException e) {
            logger.warn("Failed to parse JSON for nodeType={}: {}", section.nodeType, e.getMessage());
            return;
        }

        Map<String, List<Map<String, Object>>> subsectionMap =
                statsByNodeType.computeIfAbsent(section.nodeType, k -> new LinkedHashMap<>());

        for (Map<String, Object> stanza : stanzas) {
            String subsection = (String) stanza.get("subsection");
            if (subsection == null) continue;

            Object output = stanza.get("output");
            if (output == null) continue;

            subsectionMap.computeIfAbsent(subsection, k -> new ArrayList<>()).add(stanza);
        }

        logger.info("Processed section nodeType={}, {} stanzas", section.nodeType, stanzas.size());
    }

    private void printReport(File inputFile) {
        String filename = inputFile.getName();
        System.out.println("\n========================================");
        System.out.println("Report: " + filename);
        System.out.println("Node types found: " + statsByNodeType.keySet());
        System.out.println("========================================\n");

        for (Map.Entry<String, Map<String, List<Map<String, Object>>>> nodeEntry : statsByNodeType.entrySet()) {
            String nodeType = nodeEntry.getKey();
            Map<String, List<Map<String, Object>>> subsections = nodeEntry.getValue();

            System.out.println("--- Node Type: " + nodeType + " ---");
            printServerInfo(nodeType, subsections);
            printHostInfo(nodeType, subsections);
            printShards(nodeType, subsections);
            printDatabaseStats(nodeType, subsections);
            printCollectionStats(nodeType, subsections);
            System.out.println();
        }

        printCrossNodeComparison();
        generateHtml(inputFile);
    }

    private void generateHtml(File inputFile) {
        try {
            HtmlPrinter printer = (HtmlPrinter) applicationContext.getBean("htmlPrinterMwc");
            printer.clearModel();

            String baseName = FilenameUtils.getBaseName(inputFile.getName());
            printer.addToModel("reportName", baseName);

            List<String> nodeTypeList = new ArrayList<>(statsByNodeType.keySet());
            printer.addToModel("nodeTypes", nodeTypeList);

            Map<String, Map<String, Object>> sections = buildHtmlSections();
            printer.addToModel("sections", sections);

            List<Map<String, Object>> comparison = buildComparisonRows();
            printer.addToModel("comparison", comparison);
            printer.addToModel("hasComparison", !comparison.isEmpty());

            printer.addToModel("indexStatsTable", buildIndexStatsTable());

            File outputFile = new File(inputFile.getParentFile(), baseName + ".html");
            printer.print(outputFile);
            System.out.println("HTML report written to: " + outputFile.getPath());
        } catch (Exception e) {
            logger.error("Failed to generate HTML report: {}", e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> buildHtmlSections() {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();

        for (Map.Entry<String, Map<String, List<Map<String, Object>>>> nodeEntry : statsByNodeType.entrySet()) {
            String nodeType = nodeEntry.getKey();
            Map<String, List<Map<String, Object>>> subsections = nodeEntry.getValue();
            Map<String, Object> section = new LinkedHashMap<>();

            // serverInfo
            List<Map<String, Object>> srvStanzas = subsections.get("server_status_info");
            if (srvStanzas != null && !srvStanzas.isEmpty()) {
                Map<String, Object> output = (Map<String, Object>) srvStanzas.get(0).get("output");
                if (output != null) {
                    Map<String, Object> srv = new LinkedHashMap<>();
                    srv.put("version", output.get("version"));
                    srv.put("process", output.get("process"));
                    srv.put("uptime", toDouble(output.get("uptime")));
                    Map<String, Object> conns = (Map<String, Object>) output.get("connections");
                    if (conns != null) {
                        srv.put("connections_current", toDouble(conns.get("current")));
                        srv.put("connections_available", toDouble(conns.get("available")));
                        srv.put("connections_total", toDouble(conns.get("totalCreated")));
                    }
                    Map<String, Object> asserts = (Map<String, Object>) output.get("asserts");
                    if (asserts != null) {
                        srv.put("asserts_user", toDouble(asserts.get("user")));
                        srv.put("asserts_warning", toDouble(asserts.get("warning")));
                    }
                    section.put("serverInfo", srv);
                }
            }

            // hostInfo
            List<Map<String, Object>> hostStanzas = subsections.get("host_info");
            if (hostStanzas != null && !hostStanzas.isEmpty()) {
                Map<String, Object> output = (Map<String, Object>) hostStanzas.get(0).get("output");
                if (output != null) {
                    Map<String, Object> host = new LinkedHashMap<>();
                    Map<String, Object> system = (Map<String, Object>) output.get("system");
                    if (system != null) {
                        host.put("cores", toDouble(system.get("numCores")));
                        host.put("memSizeMB", toDouble(system.get("memSizeMB")));
                        host.put("arch", system.get("cpuArch"));
                    }
                    Map<String, Object> os = (Map<String, Object>) output.get("os");
                    if (os != null) {
                        host.put("osName", os.get("name"));
                        host.put("osVersion", os.get("version"));
                    }
                    section.put("hostInfo", host);
                }
            }

            // shards
            List<Map<String, Object>> shardStanzas = subsections.get("shards");
            if (shardStanzas != null && !shardStanzas.isEmpty()) {
                Object output = shardStanzas.get(0).get("output");
                if (output instanceof List) {
                    section.put("shards", output);
                }
            }

            // databaseStats — exclude config db
            List<Map<String, Object>> dbStanzas = subsections.get("database_stats_(mb)");
            if (dbStanzas != null) {
                List<Map<String, Object>> dbRows = new ArrayList<>();
                for (Map<String, Object> stanza : dbStanzas) {
                    Map<String, Object> output = (Map<String, Object>) stanza.get("output");
                    if (output == null || output.get("db") == null) continue;
                    String db = (String) output.get("db");
                    if ("config".equals(db)) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("db", db);
                    row.put("objects", toDouble(output.get("objects")));
                    row.put("collections", toDouble(output.get("collections")));
                    row.put("dataSize", toDouble(output.get("dataSize")));
                    row.put("storageSize", toDouble(output.get("storageSize")));
                    row.put("indexSize", toDouble(output.get("indexSize")));
                    dbRows.add(row);
                }
                section.put("databaseStats", dbRows);
            }

            // collectionStats — exclude config.* namespaces
            List<Map<String, Object>> collStanzas = subsections.get("collection_stats_(mb)");
            if (collStanzas != null) {
                List<Map<String, Object>> collRows = new ArrayList<>();
                for (Map<String, Object> stanza : collStanzas) {
                    Map<String, Object> output = (Map<String, Object>) stanza.get("output");
                    if (output == null || output.get("ns") == null) continue;
                    String ns = (String) output.get("ns");
                    if (ns.startsWith("config.")) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ns", ns);
                    row.put("count", toDouble(output.get("count")));
                    row.put("size", toDouble(output.get("size")));
                    row.put("storageSize", toDouble(output.get("storageSize")));
                    row.put("nindexes", toDouble(output.get("nindexes")));
                    row.put("totalIndexSize", toDouble(output.get("totalIndexSize")));
                    collRows.add(row);
                }
                section.put("collectionStats", collRows);
            }

            result.put(nodeType, section);
        }
        return result;
    }

    /**
     * Builds a single combined index stats table across all node types.
     * Columns are the unique hosts (from stats[].host). Duplicate (ns, key, host)
     * entries across node types are deduplicated — last write wins, so collect
     * from all sections and later sections overwrite earlier ones.
     *
     * Returns a map with:
     *   "hosts"  -> List<String>  ordered unique hostnames
     *   "rows"   -> List<Map>     each row: ns, key, hostAccesses (Map<host,Double>), total
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> buildIndexStatsTable() {
        // Use insertion-ordered structures so host columns stay consistent
        java.util.LinkedHashSet<String> hostSet = new java.util.LinkedHashSet<>();
        // (ns + "\0" + key) -> Map<host, Double accesses>
        Map<String, Map<String, Double>> accessByNsKey = new java.util.LinkedHashMap<>();

        for (Map<String, List<Map<String, Object>>> subsections : statsByNodeType.values()) {
            List<Map<String, Object>> ixStanzas = subsections.get("index_stats");
            if (ixStanzas == null) continue;

            for (Map<String, Object> stanza : ixStanzas) {
                Object rawOutput = stanza.get("output");
                if (!(rawOutput instanceof Map)) continue;
                Map<String, Object> output = (Map<String, Object>) rawOutput;
                Object rawCursor = output.get("cursor");
                if (!(rawCursor instanceof Map)) continue;
                Map<String, Object> cursor = (Map<String, Object>) rawCursor;
                String ns = (String) cursor.get("ns");
                if (ns == null || ns.startsWith("config.")) continue;
                Object rawBatch = cursor.get("firstBatch");
                if (!(rawBatch instanceof List)) continue;

                for (Object rawEntry : (List<?>) rawBatch) {
                    if (!(rawEntry instanceof Map)) continue;
                    Map<String, Object> ixEntry = (Map<String, Object>) rawEntry;
                    Object rawKey = ixEntry.get("key");
                    String keyStr = (rawKey instanceof Map) ? stringifyKey((Map<String, Object>) rawKey) : "{}";
                    String rowKey = ns + "\0" + keyStr;

                    Map<String, Double> hostAccesses = accessByNsKey.computeIfAbsent(rowKey, k -> new java.util.LinkedHashMap<>());

                    Object rawStats = ixEntry.get("stats");
                    if (!(rawStats instanceof List)) continue;
                    for (Object rawStat : (List<?>) rawStats) {
                        if (!(rawStat instanceof Map)) continue;
                        Map<?, ?> stat = (Map<?, ?>) rawStat;
                        String host = (String) stat.get("host");
                        if (host == null) continue;
                        hostSet.add(host);
                        double accesses = toLong(stat.get("accesses"));
                        // Take max across sections — same physical node may appear in multiple sections
                        hostAccesses.merge(host, accesses, Math::max);
                    }
                }
            }
        }

        // Build (ns + "\0" + keyStr) -> options string from the indexes subsection
        Map<String, String> optionsByNsKey = new java.util.LinkedHashMap<>();
        for (Map<String, List<Map<String, Object>>> subsections : statsByNodeType.values()) {
            List<Map<String, Object>> indexStanzas = subsections.get("indexes");
            if (indexStanzas == null) continue;
            for (Map<String, Object> stanza : indexStanzas) {
                Map<String, Object> cp = (Map<String, Object>) stanza.get("commandParameters");
                if (cp == null) continue;
                String db = (String) cp.get("db");
                String coll = (String) cp.get("collection");
                if (db == null || coll == null) continue;
                String ns = db + "." + coll;
                Object rawOutput = stanza.get("output");
                if (!(rawOutput instanceof List)) continue;
                for (Object rawIx : (List<?>) rawOutput) {
                    if (!(rawIx instanceof Map)) continue;
                    Map<String, Object> ix = (Map<String, Object>) rawIx;
                    Object rawKey = ix.get("key");
                    if (!(rawKey instanceof Map)) continue;
                    String keyStr = stringifyKey((Map<String, Object>) rawKey);
                    String rowKey = ns + "\0" + keyStr;
                    String opts = formatIndexOptions(ix);
                    if (!opts.isEmpty()) {
                        optionsByNsKey.put(rowKey, opts);
                    }
                }
            }
            break; // same data in every section — only need one pass
        }

        List<String> hosts = new ArrayList<>(hostSet);

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Map<String, Double>> entry : accessByNsKey.entrySet()) {
            String[] parts = entry.getKey().split("\0", 2);
            String ns = parts[0];
            String keyStr = parts.length > 1 ? parts[1] : "";
            Map<String, Double> hostAccesses = entry.getValue();

            double total = hostAccesses.values().stream().mapToDouble(Double::doubleValue).sum();

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ns", ns);
            row.put("key", keyStr);
            row.put("options", optionsByNsKey.getOrDefault(entry.getKey(), ""));
            row.put("hostAccesses", hostAccesses);
            row.put("total", total);
            rows.add(row);
        }

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("hosts", hosts);
        table.put("rows", rows);
        return table;
    }

    private List<Map<String, Object>> buildComparisonRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!statsByNodeType.containsKey("ELECTABLE") || !statsByNodeType.containsKey("PRIMARY")) {
            return rows;
        }
        Map<String, Map<String, Object>> electableColls = indexCollectionStats("ELECTABLE");
        Map<String, Map<String, Object>> primaryColls = indexCollectionStats("PRIMARY");

        java.util.Set<String> allNs = new java.util.LinkedHashSet<>();
        allNs.addAll(electableColls.keySet());
        allNs.addAll(primaryColls.keySet());

        for (String ns : allNs) {
            if (ns.startsWith("config.")) continue;
            Map<String, Object> elec = electableColls.get(ns);
            Map<String, Object> prim = primaryColls.get(ns);
            double elecCount = elec != null ? toDouble(elec.get("count")) : -1;
            double primCount = prim != null ? toDouble(prim.get("count")) : -1;
            double elecStorage = elec != null ? toDouble(elec.get("storageSize")) : 0;
            double primStorage = prim != null ? toDouble(prim.get("storageSize")) : 0;
            boolean mismatch = elecCount >= 0 && primCount >= 0 && elecCount != primCount;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ns", ns);
            row.put("electableCount", elecCount);
            row.put("primaryCount", primCount);
            row.put("electableStorage", elecStorage);
            row.put("primaryStorage", primStorage);
            row.put("delta", primCount - elecCount);
            row.put("mismatch", mismatch);
            rows.add(row);
        }
        return rows;
    }

    @SuppressWarnings("unchecked")
    private void printServerInfo(String nodeType, Map<String, List<Map<String, Object>>> subsections) {
        List<Map<String, Object>> stanzas = subsections.get("server_status_info");
        if (stanzas == null || stanzas.isEmpty()) return;

        Map<String, Object> stanza = stanzas.get(0);
        Map<String, Object> output = (Map<String, Object>) stanza.get("output");
        if (output == null) return;

        System.out.printf("  Server: version=%-12s  process=%-10s  uptime=%ss%n",
                output.get("version"),
                output.get("process"),
                output.get("uptime"));

        Map<String, Object> conns = (Map<String, Object>) output.get("connections");
        if (conns != null) {
            System.out.printf("  Connections: current=%-8s  available=%-10s  totalCreated=%s%n",
                    conns.get("current"),
                    conns.get("available"),
                    conns.get("totalCreated"));
        }

        Map<String, Object> asserts = (Map<String, Object>) output.get("asserts");
        if (asserts != null) {
            System.out.printf("  Asserts: user=%-8s  warning=%-6s  regular=%s%n",
                    asserts.get("user"),
                    asserts.get("warning"),
                    asserts.get("regular"));
        }
    }

    @SuppressWarnings("unchecked")
    private void printHostInfo(String nodeType, Map<String, List<Map<String, Object>>> subsections) {
        List<Map<String, Object>> stanzas = subsections.get("host_info");
        if (stanzas == null || stanzas.isEmpty()) return;

        Map<String, Object> stanza = stanzas.get(0);
        Map<String, Object> output = (Map<String, Object>) stanza.get("output");
        if (output == null) return;

        Map<String, Object> system = (Map<String, Object>) output.get("system");
        if (system != null) {
            System.out.printf("  Host: cores=%-4s  memSizeMB=%-10s  arch=%s%n",
                    system.get("numCores"),
                    toLong(system.get("memSizeMB")),
                    system.get("cpuArch"));
        }

        Map<String, Object> os = (Map<String, Object>) output.get("os");
        if (os != null) {
            System.out.printf("  OS: %s %s%n", os.get("name"), os.get("version"));
        }
    }

    @SuppressWarnings("unchecked")
    private void printShards(String nodeType, Map<String, List<Map<String, Object>>> subsections) {
        List<Map<String, Object>> stanzas = subsections.get("shards");
        if (stanzas == null || stanzas.isEmpty()) return;

        Map<String, Object> stanza = stanzas.get(0);
        Object output = stanza.get("output");
        if (output instanceof List) {
            List<Map<String, Object>> shards = (List<Map<String, Object>>) output;
            System.out.printf("  Shards: %d total%n", shards.size());
            for (Map<String, Object> shard : shards) {
                System.out.printf("    _id=%-30s  state=%s%n", shard.get("_id"), shard.get("state"));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void printDatabaseStats(String nodeType, Map<String, List<Map<String, Object>>> subsections) {
        List<Map<String, Object>> stanzas = subsections.get("database_stats_(mb)");
        if (stanzas == null || stanzas.isEmpty()) return;

        System.out.println("  Database Stats (MB):");
        for (Map<String, Object> stanza : stanzas) {
            Map<String, Object> output = (Map<String, Object>) stanza.get("output");
            if (output == null) continue;
            String db = (String) output.get("db");
            if (db == null) continue;
            System.out.printf("    %-50s  data=%-10.3f  storage=%-10.3f  index=%-10.3f  objects=%s%n",
                    db,
                    toDouble(output.get("dataSize")),
                    toDouble(output.get("storageSize")),
                    toDouble(output.get("indexSize")),
                    toLong(output.get("objects")));
        }
    }

    @SuppressWarnings("unchecked")
    private void printCollectionStats(String nodeType, Map<String, List<Map<String, Object>>> subsections) {
        List<Map<String, Object>> stanzas = subsections.get("collection_stats_(mb)");
        if (stanzas == null || stanzas.isEmpty()) return;

        System.out.println("  Collection Stats (MB):");
        System.out.printf("    %-60s  %10s  %10s  %12s  %8s  %8s%n",
                "Namespace", "count", "size(MB)", "storage(MB)", "nindexes", "idxSize");
        for (Map<String, Object> stanza : stanzas) {
            Map<String, Object> output = (Map<String, Object>) stanza.get("output");
            if (output == null) continue;
            String ns = (String) output.get("ns");
            if (ns == null) continue;
            System.out.printf("    %-60s  %10s  %10.3f  %12.3f  %8s  %8.3f%n",
                    ns,
                    toLong(output.get("count")),
                    toDouble(output.get("size")),
                    toDouble(output.get("storageSize")),
                    output.get("nindexes"),
                    toDouble(output.get("totalIndexSize")));
        }
    }

    @SuppressWarnings("unchecked")
    private void printCrossNodeComparison() {
        // Only meaningful if we have both ELECTABLE and PRIMARY
        if (!statsByNodeType.containsKey("ELECTABLE") || !statsByNodeType.containsKey("PRIMARY")) {
            return;
        }

        System.out.println("=== Cross-Node Collection Stats Comparison (ELECTABLE vs PRIMARY) ===");
        System.out.printf("%-60s  %12s  %12s  %12s  %12s%n",
                "Namespace", "ELEC count", "PRIM count", "ELEC stg(MB)", "PRIM stg(MB)");
        System.out.println("-".repeat(120));

        Map<String, Map<String, Object>> electableColls = indexCollectionStats("ELECTABLE");
        Map<String, Map<String, Object>> primaryColls = indexCollectionStats("PRIMARY");

        // Union of all namespaces
        java.util.Set<String> allNs = new java.util.LinkedHashSet<>();
        allNs.addAll(electableColls.keySet());
        allNs.addAll(primaryColls.keySet());

        for (String ns : allNs) {
            Map<String, Object> elec = electableColls.get(ns);
            Map<String, Object> prim = primaryColls.get(ns);

            long elecCount = elec != null ? toLong(elec.get("count")) : -1;
            long primCount = prim != null ? toLong(prim.get("count")) : -1;
            double elecStorage = elec != null ? toDouble(elec.get("storageSize")) : -1;
            double primStorage = prim != null ? toDouble(prim.get("storageSize")) : -1;

            String countFlag = (elecCount >= 0 && primCount >= 0 && elecCount != primCount) ? " *" : "";
            System.out.printf("%-60s  %12d  %12d  %12.3f  %12.3f%s%n",
                    ns, elecCount, primCount, elecStorage, primStorage, countFlag);
        }
        System.out.println("(* = count mismatch between ELECTABLE and PRIMARY)");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> indexCollectionStats(String nodeType) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> subsections = statsByNodeType.get(nodeType);
        if (subsections == null) return result;

        List<Map<String, Object>> stanzas = subsections.get("collection_stats_(mb)");
        if (stanzas == null) return result;

        for (Map<String, Object> stanza : stanzas) {
            Map<String, Object> output = (Map<String, Object>) stanza.get("output");
            if (output == null) continue;
            String ns = (String) output.get("ns");
            if (ns != null) {
                result.put(ns, output);
            }
        }
        return result;
    }

    private String formatIndexOptions(Map<String, Object> ix) {
        List<String> parts = new ArrayList<>();
        if (Boolean.TRUE.equals(ix.get("unique")))  parts.add("unique");
        if (Boolean.TRUE.equals(ix.get("sparse")))  parts.add("sparse");
        Object expiry = ix.get("expireAfterSeconds");
        if (expiry instanceof Number) {
            long secs = ((Number) expiry).longValue();
            if (secs == 0) {
                parts.add("ttl:field-date");
            } else if (secs % 86400 == 0) {
                parts.add("ttl:" + (secs / 86400) + "d");
            } else if (secs % 3600 == 0) {
                parts.add("ttl:" + (secs / 3600) + "h");
            } else if (secs % 60 == 0) {
                parts.add("ttl:" + (secs / 60) + "m");
            } else {
                parts.add("ttl:" + secs + "s");
            }
        }
        if (ix.containsKey("partialFilterExpression")) parts.add("partial");
        if (ix.containsKey("weights"))                 parts.add("text");
        if (ix.containsKey("2dsphereIndexVersion"))    parts.add("2dsphere");
        if (ix.containsKey("bits") || ix.containsKey("min") && ix.containsKey("max")) parts.add("2d");
        if (Boolean.TRUE.equals(ix.get("hidden")))     parts.add("hidden");
        Object collation = ix.get("collation");
        if (collation instanceof Map) {
            Object locale = ((Map<?, ?>) collation).get("locale");
            if (locale != null) parts.add("collation:" + locale);
        }
        return String.join(", ", parts);
    }

    private String stringifyKey(Map<String, Object> keyMap) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> e : keyMap.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append(": ").append(e.getValue());
        }
        return sb.toString();
    }

    private double toDouble(Object obj) {
        if (obj instanceof Number) return ((Number) obj).doubleValue();
        if (obj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) obj;
            if (map.containsKey("$numberLong")) return toDouble(map.get("$numberLong"));
            if (map.containsKey("$numberDouble")) return toDouble(map.get("$numberDouble"));
        }
        if (obj instanceof String) {
            try { return Double.parseDouble((String) obj); } catch (NumberFormatException ignored) {}
        }
        return 0.0;
    }

    private long toLong(Object obj) {
        if (obj instanceof Number) return ((Number) obj).longValue();
        if (obj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) obj;
            if (map.containsKey("$numberLong")) return toLong(map.get("$numberLong"));
        }
        if (obj instanceof String) {
            try { return Long.parseLong((String) obj); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    private static class Section {
        final String nodeType;
        final String jsonText;

        Section(String nodeType, String jsonText) {
            this.nodeType = nodeType;
            this.jsonText = jsonText;
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 1) {
            System.err.println("Usage: java MwcMultiSectionParser <inputFile> [inputFile2 ...]");
            System.exit(1);
        }
        for (String arg : args) {
            MwcMultiSectionParser parser = new MwcMultiSectionParser();
            parser.parse(new File(arg));
        }
    }
}
