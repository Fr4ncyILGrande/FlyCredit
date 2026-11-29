package it.flycredit;

import it.flycredit.integration.ClaimAccess;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.comments.CommentType;
import org.yaml.snakeyaml.events.CommentEvent;
import org.yaml.snakeyaml.events.DocumentEndEvent;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;

/** Updates stock comments and installs newly introduced settings in existing configurations. */
final class ConfigComments {
    private ConfigComments() {}

    private static final String OWNER_RULE =
            "Claim owners can fly. Set flight.allowed-trust-types to allow guests with personal claim trust.";
    private static final String PERSONAL_RULE = "Public, group, or clan trust alone does not grant flight.";
    private static final String OPERATOR_RULE = "Operators and administrators must meet the same claim requirements.";
    private static final String SUBCLAIM_RULE =
            "Subclaims with parent inheritance enabled also accept the configured personal trust types from their parents.";

    // Only the exact stock comments from the previous release have known fingerprints.
    private static final Map<String, String> ENGLISH_REPLACEMENTS = Map.ofEntries(
            Map.entry("5c4c76e5b36dd3f719e190fc8505ce8241e929f83b5d182c64f8565e55509f7d",
                    "List the LuckPerms groups on this server that may receive flight credit."),
            Map.entry("6bbf2302701555cc69943c8bb2afe3a2d37c45dde69cef324dee7356e86d7f1f",
                    "An empty list disables transfers. Players can still use their own flight credit."),
            Map.entry("5f58b1a19c3635a90b9b80f5f9f9f59763ab2d89028257cb2a8cc219744355b3",
                    "Restart the server after changing this list."),
            Map.entry("35f0c004a4ec70a3832634e8606f092fbbcce0755991b9a16da0f8000f730898",
                    "Giving credit requires flycredit.pay, which all players have by default."),
            Map.entry("6b9671eb80cd4fbbc2dd852810c14c7b642fe5c0983e4bc3c67a00796291bf24",
                    "DIRECT requires a group assigned directly to the recipient."),
            Map.entry("4d2bb868db02cb67caf89b29c84b43c96c148596c6b7f23b9dd590dce4984d1b",
                    "INHERITED also accepts groups inherited through LuckPerms."),
            Map.entry("6fabb27a0d2a9711975df77f27c86d9da6d392a2c6b7c5bca31a50aaf3075e25",
                    "Protection covers one landing. The first landing also ends Slow Falling."),
            Map.entry("ce290adb05edeac1742721f43ac5321414e906e8124dd1d8d8a0c7c162f65424",
                    "After a logout or restart, only the time left in the protection window resumes."),
            Map.entry("750295baf4163260f10a71b1a5d6751ffa3a23e4d98a36144fb15c33bb5e16c6",
                    "Flight usage is saved asynchronously. Transfers and reservations use transactions."),
            Map.entry("92afd6518723b31eaca0f8b634490040eda0f91a314c853a102091f8c7f25ad3",
                    OWNER_RULE),
            Map.entry("c80454cafae0f6584bea945853ad89c21277ddf00d0036281685ae5ff97ebae0",
                    SUBCLAIM_RULE),
            Map.entry("a7ba6a5435e22d942ad1f85ad27005c6e06af6c02cee7c1d1592e171893c5852",
                    PERSONAL_RULE),
            Map.entry("d91995f7f7a15fd2aca993e3d31a562f74ba0f4d429d1314f11b0a472437fb7d",
                    OPERATOR_RULE),
            Map.entry("83df87444ffe68d2e371ee078691605542440431616da21013f4a728440c4408",
                    "FlyCredit 1.0.0 — Paper / Purpur 26.3, Java 25"),
            Map.entry("e1520ae963c5fb5feda412286c8df20bb30bdfb628cb6e8c2600156fcba1c611", OWNER_RULE),
            Map.entry("47681ce76f26341381e76947b6d20d6271efa62e06754b25bf49476267a3c58e", OWNER_RULE),
            Map.entry("3e58c32b52c5ac7c581a0658f9172c1b0fa6c03455fcc983063764581371cb92", SUBCLAIM_RULE),
            Map.entry("3073a35c0671047ca653ec7d551f78e522ae79ea9f78ad2d430c38bbab1ee4ee", PERSONAL_RULE),
            Map.entry("c716ed345e4c93ba285572d81d7f139ca5b030e2a0866ee6e9a9c2ea0c660bab", OPERATOR_RULE),
            Map.entry("3947d92795aaf5e48a96b17d1fdcc9fcb2b121793c60c18d4c9768e29f1a82ba",
                    "Players spend no credit on the ground, outside eligible claims, or offline."),
            Map.entry("950a5c71db943e8df5e63d810fd43553da9025d0f2d26bc820548eea8cb40afa",
                    "PlayTimeManager tracks playtime and manages rank promotions."),
            Map.entry("9d45b23b8abff116235e969716ebfb6a486c0fb20a3b34a8bed8d402ed2b0809",
                    "LuckPerms groups that may receive credit through /flycredit give.")
    );

    static void update(Path config) throws IOException, InvalidConfigurationException {
        if (!Files.isRegularFile(config)) return;
        Path target = config.toRealPath();
        String original = Files.readString(target);
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        // Reject ambiguous input before a YAML round-trip can discard an administrator's settings.
        var safe = new Yaml(new SafeConstructor(options));
        Object values = safe.load(original);
        validateSettings(values, new IdentityHashMap<>());
        String updated = addMissingTrustSetting(translateStockComments(original), values, safe);
        if (original.equals(updated)) return;
        Path staged = Files.createTempFile(target.getParent(), ".flycredit-config-", ".tmp");
        try {
            Files.copy(target, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            Files.writeString(staged, updated);
            if (Files.readString(target).equals(original)) {
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    // Bukkit expands sections recursively. Shared YAML settings are valid; a path back to
    // an ancestor cannot be represented by a Bukkit configuration section.
    static void validateSettings(Object value, IdentityHashMap<Object, Boolean> visited) throws InvalidConfigurationException {
        if (!(value instanceof Map<?, ?> || value instanceof Iterable<?>)) return;
        Boolean complete = visited.putIfAbsent(value, false);
        if (complete != null) {
            if (!complete) throw new InvalidConfigurationException("Recursive configuration references are not supported.");
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                validateSettings(entry.getKey(), visited);
                validateSettings(entry.getValue(), visited);
            }
        } else for (Object entry : (Iterable<?>) value) validateSettings(entry, visited);
        visited.put(value, true);
    }

    private static String addMissingTrustSetting(String source, Object values, Yaml safe) throws InvalidConfigurationException, IOException {
        if (values == null) return extendEmptyDocument(source, safe);
        // Load the file itself: the plugin's bundled defaults must not mask a missing on-disk setting.
        var config = new YamlConfiguration();
        config.loadFromString(source);
        if (config.contains(ClaimAccess.TRUST_SETTING)) return source;
        if (config.contains("flight") && !config.isConfigurationSection("flight")) {
            throw new InvalidConfigurationException("The flight setting must be a YAML section.");
        }
        // Bukkit's configuration paths split literal dots and omit explicit nulls on save.
        // Extend the YAML document itself and independently verify every original setting.
        if (!(values instanceof Map<?, ?> original)) throw new InvalidConfigurationException("The configuration must be a YAML mapping.");
        if (original.containsKey(ClaimAccess.TRUST_SETTING)) return source;
        var expectedFlight = new LinkedHashMap<Object, Object>();
        if (original.get("flight") instanceof Map<?, ?> previous) {
            // Bukkit omits explicit nulls. An empty guest setting already means owners only.
            if (previous.containsKey("allowed-trust-types")) return source;
            expectedFlight.putAll(previous);
        }
        expectedFlight.put("allowed-trust-types", List.of());
        var expected = new LinkedHashMap<Object, Object>(original);
        expected.put("flight", expectedFlight);
        var input = new LoaderOptions().setProcessComments(true);
        var output = new DumperOptions();
        output.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        output.setProcessComments(true);
        var yaml = new Yaml(new SafeConstructor(input),
                new Representer(output), output, input);
        var root = (MappingNode) yaml.compose(new StringReader(source));
        addTrustNode(yaml, root, expectedFlight);
        var writer = new StringWriter();
        yaml.serialize(root, writer);
        String result = writer.toString();
        if (!sameSettings(expected, safe.load(result))) throw new IOException("Could not add the guest flight setting while preserving all existing configuration values.");
        return result;
    }

    private static String extendEmptyDocument(String source, Yaml safe) throws InvalidConfigurationException {
        int end = source.length();
        for (var event : safe.parse(new StringReader(source))) {
            if (event instanceof ScalarEvent scalar
                    && scalar.getStartMark().getIndex() != scalar.getEndMark().getIndex())
                throw new InvalidConfigurationException("The configuration must be a YAML mapping.");
            if (event instanceof DocumentEndEvent boundary && boundary.getExplicit())
                end = source.offsetByCodePoints(0, boundary.getStartMark().getIndex());
        }
        String header = source.substring(0, end);
        String eol = source.contains("\r\n") ? "\r\n" : "\n";
        String newline = header.isEmpty() || header.endsWith("\n") || header.endsWith("\r") ? "" : eol;
        return header + newline + "flight:" + eol + "  allowed-trust-types: []" + eol + source.substring(end);
    }

    private static void addTrustNode(Yaml yaml, MappingNode root, Map<?, ?> expectedFlight) {
        var setting = ((MappingNode) yaml.compose(new StringReader("""
                # Personal GriefDefender trust types for guest flight. Leave empty for owners only.
                allowed-trust-types: []
                """))).getValue().getFirst();
        var entry = root.getValue().listIterator();
        while (entry.hasNext()) {
            NodeTuple tuple = entry.next();
            if (!(tuple.getKeyNode() instanceof ScalarNode key) || !key.getValue().equals("flight")) continue;
            if (tuple.getValueNode() instanceof MappingNode flight && flight.getAnchor() == null) {
                flight.getValue().add(setting);
            } else {
                // Keep a shared anchor intact for every other consumer of the old mapping.
                var fields = new ArrayList<NodeTuple>();
                if (tuple.getValueNode() instanceof MappingNode shared) {
                    var merge = new ScalarNode(Tag.MERGE, "<<", null, null, DumperOptions.ScalarStyle.PLAIN);
                    fields.add(new NodeTuple(merge, shared));
                }
                fields.add(setting);
                entry.set(new NodeTuple(key, new MappingNode(Tag.MAP, fields, DumperOptions.FlowStyle.BLOCK)));
            }
            return;
        }
        root.getValue().add(new NodeTuple(yaml.represent("flight"), yaml.represent(expectedFlight)));
    }

    private static boolean sameSettings(Object previous, Object next) {
        if (previous instanceof Map<?, ?> a && next instanceof Map<?, ?> b)
            return a.keySet().equals(b.keySet()) && a.entrySet().stream()
                    .allMatch(entry -> sameSettings(entry.getValue(), b.get(entry.getKey())));
        if (previous instanceof List<?> a && next instanceof List<?> b) {
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) if (!sameSettings(a.get(i), b.get(i))) return false;
            return true;
        }
        return java.util.Objects.deepEquals(previous, next);
    }

    static String translateStockComments(String source) {
        var parser = new Yaml(new LoaderOptions().setProcessComments(true));
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        StringBuilder translated = null;
        int markIndex = 0, charIndex = 0, copied = 0;
        for (var event : parser.parse(new StringReader(source))) {
            if (!(event instanceof CommentEvent comment) || comment.getCommentType() != CommentType.BLOCK) continue;
            String value = comment.getValue().strip();
            String hash = HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
            String english = ENGLISH_REPLACEMENTS.get(hash);
            if (english == null) continue;
            // SnakeYAML indexes Unicode code points. Copy the exact source range, including
            // supplementary characters, original indentation, trailing space and YAML line endings.
            int begin = comment.getStartMark().getIndex();
            int end = comment.getEndMark().getIndex();
            int start = source.offsetByCodePoints(charIndex, begin - markIndex);
            int stop = source.offsetByCodePoints(start, end - begin);
            markIndex = end;
            charIndex = stop;
            if (start < copied || start >= stop || source.charAt(start) != '#') continue;
            String raw = source.substring(start + 1, stop);
            if (!raw.strip().equals(value)) continue;
            if (translated == null) translated = new StringBuilder(source.length());
            translated.append(source, copied, start).append("# ").append(english);
            copied = start + 1 + raw.stripTrailing().length();
        }
        return translated == null ? source : translated.append(source, copied, source.length()).toString();
    }
}
