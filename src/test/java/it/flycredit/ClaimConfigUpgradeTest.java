package it.flycredit;

import it.flycredit.integration.ClaimAccess;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ClaimConfigUpgradeTest {
    @TempDir Path directory;
    @Test void duplicateConfigurationKeysNeverOverwriteAnAdministratorsOriginalFile() throws Exception {
        Path file = directory.resolve("config.yml");
        String original = "flight:\n  bossbar: true\n  bossbar: false\n";
        Files.writeString(file, original);
        assertThrows(org.yaml.snakeyaml.error.YAMLException.class, () -> ConfigComments.update(file));
        assertEquals(original, Files.readString(file));
    }

    @Test void updatingAnExistingServerAddsAnEmptyListAndKeepsItsSettings() throws Exception {
        Path file = directory.resolve("config.yml");
        Files.writeString(file, """
                # Our server configuration
                transfer:
                  # Keep our recipient groups
                  allowed-recipient-groups: [staff, veteran]
                  membership: INHERITED
                flight:
                  bossbar: false
                  fall-protection-seconds: 8
                storage: {checkpoint-ticks: 40}
                custom: 'Keep # this value'
                # Players can fly in claims they own or where they have personal BUILDER or MANAGER trust.
                """);
        ConfigComments.update(file);
        String updated = Files.readString(file);
        var config = new YamlConfiguration();
        config.loadFromString(updated);
        assertEquals(List.of(), config.getList(ClaimAccess.TRUST_SETTING));
        assertEquals(List.of("staff", "veteran"), config.getStringList("transfer.allowed-recipient-groups"));
        assertEquals("INHERITED", config.getString("transfer.membership"));
        assertFalse(config.getBoolean("flight.bossbar", true));
        assertEquals(8, config.getInt("flight.fall-protection-seconds"));
        assertEquals(40, config.getInt("storage.checkpoint-ticks"));
        assertEquals("Keep # this value", config.getString("custom"));
        assertTrue(updated.contains("# Keep our recipient groups"));
        assertFalse(updated.contains("personal BUILDER or MANAGER trust"));
        ConfigComments.update(file);
        assertEquals(updated, Files.readString(file));
    }

    @Test void restartingPreservesTheAdministratorsChosenListAndComments() throws Exception {
        Path file = directory.resolve("config.yml");
        String source = "flight:\n  allowed-trust-types: [container] # chosen for this server\n";
        Files.writeString(file, source);
        ConfigComments.update(file);
        assertEquals(source, Files.readString(file));
    }

    @Test void addingTheGuestSettingKeepsCustomYamlValuesAndReferences() throws Exception {
        String input = """
                # 📦 Existing settings
                shared: &base {bossbar: false, label: 'world.one'}
                custom:
                  explicit-null: null
                  'part.with.dots': 7
                  nested: *base
                flight: *base
                """;
        Path file = directory.resolve("config.yml");
        Files.writeString(file, input);
        ConfigComments.update(file);
        var yaml = new org.yaml.snakeyaml.Yaml();
        java.util.Map<?, ?> before = yaml.load(input);
        java.util.Map<?, ?> after = yaml.load(Files.readString(file));
        assertEquals(before.get("custom"), after.get("custom"));
        assertEquals(before.get("shared"), after.get("shared"));
        var flight = (java.util.Map<?, ?>) after.get("flight");
        assertEquals(false, flight.get("bossbar"));
        assertEquals(List.of(), flight.get("allowed-trust-types"));
        assertTrue(Files.readString(file).contains("# 📦 Existing settings"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "# Keep this header\n", "---\n# Keep this header\n...\n", "flight: {bossbar: false}\n", "{flight: {}, custom: null}\n",
            "defaults: &defaults {flight: {bossbar: false}}\n<<: *defaults\n",
            "flight: &shared\n  bossbar: false\ncopy: *shared\n",
            "custom: !!binary SGVsbG8=\nflight: {}\n"})
    void legacyYamlFormsKeepTheirValuesOnTwoRestarts(String original) throws Exception {
        Path file = directory.resolve("config.yml");
        Files.writeString(file, original);
        ConfigComments.update(file);
        String result = Files.readString(file);
        var yaml = new org.yaml.snakeyaml.Yaml();
        java.util.Map<?, ?> before = yaml.load(original);
        java.util.Map<?, ?> after = yaml.load(result);
        assertEquals(List.of(), ((java.util.Map<?, ?>) after.get("flight")).get("allowed-trust-types"));
        if (before != null) for (var field : before.entrySet()) {
            if (field.getKey().equals("flight")) {
                var flight = new java.util.LinkedHashMap<>((java.util.Map<?, ?>) after.get("flight"));
                flight.remove("allowed-trust-types");
                assertEquals(field.getValue(), flight);
            } else {
                assertTrue(after.containsKey(field.getKey()));
                assertTrue(java.util.Objects.deepEquals(field.getValue(), after.get(field.getKey())));
            }
        }
        if (original.contains("# Keep this header")) assertTrue(result.contains("# Keep this header"));
        ConfigComments.update(file);
        assertEquals(result, Files.readString(file));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"flight: {allowed-trust-types: null, bossbar: false}\n",
            "flight.allowed-trust-types: null\ncustom: 7\n",
            "flight:\n  allowed-trust-types: # Owners only\n  bossbar: false\n"})
    void anExplicitlyEmptyTrustSettingSurvivesRestartsVerbatim(String original) throws Exception {
        Path file = directory.resolve("config.yml");
        Files.writeString(file, original);
        ConfigComments.update(file); ConfigComments.update(file);
        assertEquals(original, Files.readString(file));
        var config = new YamlConfiguration();
        config.loadFromString(original);
        assertTrue(ClaimAccess.fromConfig(config, java.util.logging.Logger.getAnonymousLogger()).guestTypeIds().isEmpty());
    }

    @Test void anExplicitNullDocumentIsLeftUntouched() throws Exception {
        Path file = directory.resolve("config.yml");
        Files.writeString(file, "null\n");
        assertThrows(org.bukkit.configuration.InvalidConfigurationException.class, () -> ConfigComments.update(file));
        assertEquals("null\n", Files.readString(file));
    }

    @Test void repeatedSharedSettingsRemainUsableAcrossAnUpgrade() throws Exception {
        Path file = directory.resolve("shared.yml");
        String input = "defaults: &shared {fall-protection-seconds: 5, bossbar: false}\n"
                + "flight: *shared\ncustom: {east: *shared, west: *shared}\n";
        Files.writeString(file, input);
        ConfigComments.update(file);
        var cfg = YamlConfiguration.loadConfiguration(file.toFile());
        for (String path : List.of("flight", "custom.east", "custom.west")) {
            assertEquals(5, cfg.getInt(path + ".fall-protection-seconds")); assertFalse(cfg.getBoolean(path + ".bossbar"));
        }
        assertTrue(cfg.isList("flight.allowed-trust-types")); assertFalse(cfg.contains("custom.east.allowed-trust-types"));
    }

    @Test void anInvalidObjectGraphIsRejectedBeforeBukkitExpandsTheSettings() {
        var parent = new java.util.LinkedHashMap<String, Object>();
        var children = new java.util.ArrayList<Object>();
        parent.put("custom", children); children.add(parent);
        assertThrows(org.bukkit.configuration.InvalidConfigurationException.class,
                () -> ConfigComments.validateSettings(parent, new java.util.IdentityHashMap<>()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"\n", "\r\n", "\r", "\u0085", "\u2028", "\u2029"})
    void recognizedCommentsPreserveYamlLineBreaksAndAdjacentUserText(String newline) {
        String old = "Subclaims follow GriefDefender’s inheritance settings.";
        String replacement = "Subclaims with parent inheritance enabled also accept the configured personal trust types from their parents.";
        String head = "# Server 🌲" + newline + "custom: '" + old + "'" + newline + "# ";
        String tail = "  " + newline + "flight: {allowed-trust-types: []}" + newline + "# 🧭 end" + newline;
        assertEquals(head + replacement + tail, ConfigComments.translateStockComments(head + old + tail));
    }
}
