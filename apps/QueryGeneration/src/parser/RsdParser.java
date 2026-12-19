package parser;

import model.ColumnMetadata;
import model.TableMetadata;
import org.w3c.dom.*;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class RsdParser {

    // ─── Driver classification ────────────────────────────────────────────────

    public enum DriverType { STATIC, SEMI_DYNAMIC, DYNAMIC }

    /**
     * Classifies the driver by inspecting the RSD folder:
     * <ul>
     *   <li>STATIC      — business RSDs present, sys_tables.rsd absent</li>
     *   <li>SEMI_DYNAMIC — business RSDs present, sys_tables.rsd present</li>
     *   <li>DYNAMIC     — no business RSDs (sys_tables.rsd may or may not exist)</li>
     * </ul>
     */
    public static DriverType detectDriverType(String folderPath) {
        File folder = new File(folderPath);
        if (!folder.isDirectory()) return DriverType.DYNAMIC;

        boolean hasSysTables = new File(folder, "sys_tables.rsd").exists();

        File[] businessRsds = folder.listFiles((dir, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".rsd") && !lower.startsWith("sys_");
        });
        int businessCount = (businessRsds != null) ? businessRsds.length : 0;

        if (businessCount == 0)  return DriverType.DYNAMIC;
        if (hasSysTables)        return DriverType.SEMI_DYNAMIC;
        return DriverType.STATIC;
    }

    // ─── RSD parsing ─────────────────────────────────────────────────────────

    /**
     * Parse a single RSD file for a given table name (case-insensitive match).
     * Returns null if the file doesn't exist or fails to parse.
     */
    public static TableMetadata parseTable(String rsdPath, String tableName) {
        if (rsdPath == null || rsdPath.isBlank() || tableName == null) return null;
        File f = new File(rsdPath, tableName + ".rsd");
        if (!f.isFile()) {
            File dir = new File(rsdPath);
            File[] hits = dir.listFiles((d, n) -> n.equalsIgnoreCase(tableName + ".rsd"));
            if (hits == null || hits.length == 0) return null;
            f = hits[0];
        }
        try { return parseRsdFile(f); } catch (Exception e) {
            System.err.println("[RSD parse: " + tableName + "] " + e.getMessage());
            return null;
        }
    }

    /**
     * Parse all business-object RSD files in the folder, skipping any sys_* files.
     */
    public static List<TableMetadata> parseAllRsdFiles(String folderPath) {
        List<TableMetadata> tables = new ArrayList<>();
        File folder = new File(folderPath);
        if (!folder.isDirectory()) return tables;

        // Only include business RSDs — never sys_* system objects
        File[] rsdFiles = folder.listFiles((dir, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".rsd") && !lower.startsWith("sys_");
        });
        if (rsdFiles == null) return tables;

        for (File rsdFile : rsdFiles) {
            try {
                TableMetadata table = parseRsdFile(rsdFile);
                if (table != null) tables.add(table);
            } catch (Exception e) {
                System.err.println("Error parsing " + rsdFile.getName() + ": " + e.getMessage());
            }
        }
        tables.sort((a, b) -> a.getTableName().compareToIgnoreCase(b.getTableName()));
        return tables;
    }

    /**
     * Pre-process RSD content to escape invalid XML characters inside attribute values.
     * Some RSD files contain raw < and > in attribute values like supportedoperators="<=,<,=,!=,>,>="
     */
    public static String sanitizeRsdContent(String content) {
        // Pattern to match attribute values containing < or > inside quotes
        // We process each attribute value and escape < > within them
        StringBuilder result = new StringBuilder();
        boolean inTag = false;
        boolean inAttrValue = false;
        char quoteChar = 0;

        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);

            if (!inTag) {
                if (c == '<') {
                    // Check if this looks like a tag start (not an unescaped < in text)
                    // Look ahead for valid tag patterns
                    inTag = true;
                }
                result.append(c);
            } else if (!inAttrValue) {
                if (c == '\'' || c == '"') {
                    inAttrValue = true;
                    quoteChar = c;
                    result.append(c);
                } else if (c == '>') {
                    inTag = false;
                    result.append(c);
                } else {
                    result.append(c);
                }
            } else {
                // Inside attribute value
                if (c == quoteChar) {
                    inAttrValue = false;
                    result.append(c);
                } else if (c == '<') {
                    result.append("&lt;");
                } else if (c == '>' ) {
                    result.append("&gt;");
                } else {
                    result.append(c);
                }
            }
        }
        return result.toString();
    }

    private static TableMetadata parseRsdFile(File file) throws Exception {
        String tableName = file.getName().replace(".rsd", "");

        // Read and sanitize content
        String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        content = sanitizeRsdContent(content);

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.parse(new org.xml.sax.InputSource(new StringReader(content)));

        List<ColumnMetadata> columns = new ArrayList<>();

        // Parse <attr> elements (regular columns)
        NodeList attrNodes = doc.getElementsByTagName("attr");
        for (int i = 0; i < attrNodes.getLength(); i++) {
            ColumnMetadata col = parseColumnNode(attrNodes.item(i), false);
            if (col != null) columns.add(col);
        }

        // Parse <input> elements (pseudocolumns)
        NodeList inputNodes = doc.getElementsByTagName("input");
        for (int i = 0; i < inputNodes.getLength(); i++) {
            ColumnMetadata col = parseColumnNode(inputNodes.item(i), true);
            if (col != null) columns.add(col);
        }

        if (columns.isEmpty()) return null;
        TableMetadata table = new TableMetadata(tableName, columns);
        applyOperationCapabilities(table, content);
        return table;
    }

    /**
     * Determine which DML operations the object supports from its RSD script methods.
     * CData RSDs define operations via <rsb:script method="GET|POST|PUT|MERGE|DELETE">
     * (namespace prefix varies), so we match on the raw content:
     *   POST         -> INSERT, PUT/MERGE/PATCH -> UPDATE, DELETE -> DELETE.
     * If no explicit method blocks are found, fall back to column readonly flags
     * (any non-readonly, non-key column implies insert/update are likely supported).
     */
    private static void applyOperationCapabilities(TableMetadata table, String content) {
        String upper = content == null ? "" : content.toUpperCase();
        boolean hasPost   = upper.contains("METHOD=\"POST\"")   || upper.contains("METHOD='POST'");
        boolean hasPut    = upper.contains("METHOD=\"PUT\"")    || upper.contains("METHOD='PUT'");
        boolean hasMerge  = upper.contains("METHOD=\"MERGE\"")  || upper.contains("METHOD='MERGE'");
        boolean hasPatch  = upper.contains("METHOD=\"PATCH\"")  || upper.contains("METHOD='PATCH'");
        boolean hasDelete = upper.contains("METHOD=\"DELETE\"") || upper.contains("METHOD='DELETE'");
        boolean anyMethod = upper.contains("METHOD=");

        if (anyMethod) {
            table.setInsertSupported(hasPost);
            table.setUpdateSupported(hasPut || hasMerge || hasPatch);
            table.setDeleteSupported(hasDelete);
        } else {
            // No script method blocks — infer from columns
            boolean writable = false;
            for (ColumnMetadata c : table.getColumns()) {
                if (!c.isReadonly() && !c.isKey() && !c.isPseudoColumn()) { writable = true; break; }
            }
            table.setInsertSupported(writable);
            table.setUpdateSupported(writable);
            table.setDeleteSupported(writable);
        }
        table.setCapabilitiesKnown(true);
    }

    private static ColumnMetadata parseColumnNode(Node node, boolean isPseudo) {
        NamedNodeMap attrs = node.getAttributes();
        if (attrs == null) return null;

        String name = getAttr(attrs, "name");
        if (name == null || name.isEmpty()) return null;

        String xsType = getAttr(attrs, "xs:type");
        if (xsType == null) xsType = "string";

        boolean isKey      = "true".equalsIgnoreCase(getAttr(attrs, "key"));
        boolean isReadonly = "true".equalsIgnoreCase(getAttr(attrs, "readonly"));
        boolean isQueryable  = "true".equalsIgnoreCase(getAttr(attrs, "other:queryable"));
        boolean isMirror     = "true".equalsIgnoreCase(getAttr(attrs, "other:mirror"));
        boolean isRequired   = "true".equalsIgnoreCase(getAttr(attrs, "required"));
        String supportedOps  = getAttr(attrs, "other:supportedOperators");
        if (supportedOps == null) supportedOps = getAttr(attrs, "other:supportedoperators");
        // A column that declares other:supportedOperators is filterable even when
        // other:filterable is absent or false — the driver still pushes those operators down.
        boolean isFilterable = "true".equalsIgnoreCase(getAttr(attrs, "other:filterable"))
                || (supportedOps != null && !supportedOps.isBlank());
        String description = getAttr(attrs, "description");
        if (description == null) description = getAttr(attrs, "desc");

        // ── Allowed values for enum / picklist columns ────────────────────────
        // 1. Comma-separated attribute — try several naming conventions CData uses
        List<String> allowedValues = new ArrayList<>();
        for (String attrName : new String[]{
                "other:allowedValues", "other:allowedvalues",
                "other:validValues",   "other:validvalues",
                "other:values",        "other:enumValues", "other:enumvalues",
                "values"}) {
            String av = getAttr(attrs, attrName);
            if (av != null && !av.isBlank()) {
                for (String v : av.split(",")) {
                    String t = v.trim();
                    if (!t.isEmpty()) allowedValues.add(t);
                }
                break;
            }
        }
        // 2. Child <item name="..."> elements (used by some CData RSDs)
        if (allowedValues.isEmpty()) {
            NodeList children = node.getChildNodes();
            for (int k = 0; k < children.getLength(); k++) {
                Node child = children.item(k);
                String localName = child.getLocalName();
                if (localName == null) localName = child.getNodeName();
                if ("item".equalsIgnoreCase(localName)) {
                    NamedNodeMap ca = child.getAttributes();
                    if (ca != null) {
                        String itemName = getAttr(ca, "name");
                        if (itemName != null && !itemName.isBlank())
                            allowedValues.add(itemName.trim());
                    }
                }
            }
        }

        ColumnMetadata col = new ColumnMetadata(name, xsType, isKey, isReadonly,
                isFilterable, isMirror, isPseudo,
                supportedOps != null ? supportedOps : "", isQueryable,
                description != null ? description : "", isRequired);
        if (!allowedValues.isEmpty()) col.setAllowedValues(allowedValues);
        col.setReferences(getAttr(attrs, "references"));
        col.setInsertRequired(boolAttr(attrs, "other:isRequired", "other:insertrequired", "other:required"));
        col.setInsertable(boolAttr(attrs, "insertable", "other:isInsertable", "other:insertable"));
        col.setUpdatable(boolAttr(attrs, "updatable", "updateable", "other:isUpdateable", "other:isUpdatable", "other:updatable", "other:updateable"));
        col.setPathParameter("true".equalsIgnoreCase(getAttr(attrs, "other:pathparameter")));
        return col;
    }

    private static Boolean boolAttr(NamedNodeMap attrs, String... names) {
        for (String n : names) {
            String v = getAttr(attrs, n);
            if (v != null && !v.isBlank()) return "true".equalsIgnoreCase(v.trim());
        }
        return null;
    }

    private static String getAttr(NamedNodeMap attrs, String name) {
        Node n = attrs.getNamedItem(name);
        return n != null ? n.getNodeValue() : null;
    }
}
