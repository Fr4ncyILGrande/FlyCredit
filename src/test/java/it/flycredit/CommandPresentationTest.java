package it.flycredit;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static it.flycredit.ChatOutput.*;
import it.flycredit.integration.PlayTimeHook;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommandPresentationTest {
    final FlyCreditPlugin plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
    final FlyCreditCommands commands = new FlyCreditCommands(plugin);
    final Command command = mock(Command.class);
    final Player player = mock(Player.class);
    final Server server = mock(Server.class);
    final PlayTimeHook ranks = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));

    @BeforeEach void setup() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.playtime()).thenReturn(ranks);
        when(ranks.recipientGroups()).thenReturn(Set.of("member"));
        doCallRealMethod().when(plugin).message(any(), anyString(), any(Object[].class));
        when(command.getName()).thenReturn("flycredit");
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.hasPermission("flycredit.use")).thenReturn(true);
        when(player.hasPermission("flycredit.pay")).thenReturn(true);
    }

    @Test void aDisconnectDuringTabCompletionLeavesOtherEligiblePlayersVisible() {
        var first = mock(Player.class);
        var second = mock(Player.class);
        when(first.getName()).thenReturn("Alex"); when(second.getName()).thenReturn("Beth");
        var online = new ArrayList<>(List.of(first, second));
        doReturn(online).when(server).getOnlinePlayers();
        when(player.canSee(any(Player.class))).thenReturn(true);
        when(ranks.canReceive(first)).thenAnswer(call -> { online.remove(second); return true; });
        when(first.isOnline()).thenReturn(true);
        when(second.isOnline()).thenAnswer(call -> online.contains(second));
        when(ranks.canReceive(second)).thenReturn(true);
        assertEquals(List.of("Alex"), commands.onTabComplete(player, command, "flycredit", new String[]{"give", ""}));
    }

    @Test void rootSuggestionsHideTechnicalNamesAndPreserveOtherPlugins() {
        var entries = new ArrayList<>(List.of("flycredit", "fc", "flycreditadd", "flycreditinfo",
                "flycredit:flycredit", "flycredit:flycreditadd", "flycredit:flycreditinfo", "flycredit:fc",
                "worldedit:wand", "help"));
        commands.commandList(new PlayerCommandSendEvent(player, entries));
        assertEquals(List.of("flycredit", "fc", "worldedit:wand", "help"), entries);
    }

    @Test void completionsReflectAvailableCommandsWithoutAutomaticDurationExamples() {
        var normal = commands.onTabComplete(player, command, "flycredit", new String[]{""});
        assertEquals(List.of("give", "help", "info", "off"), normal);
        assertFalse(normal.contains("add"));
        assertFalse(normal.contains("diagnostics"));

        when(player.hasPermission("flycredit.admin")).thenReturn(true);
        var staff = commands.onTabComplete(player, command, "flycredit", new String[]{""});
        assertTrue(staff.containsAll(List.of("add", "diagnostics", "info")));
        assertEquals(1, staff.stream().filter("info"::equals).count());
        assertTrue(commands.onTabComplete(player, command, "flycredit", new String[]{"add", "Alex", "1"}).isEmpty());
        assertFalse(commands.onTabComplete(player, command, "fc", new String[]{""}).contains("1"));

        var console = mock(ConsoleCommandSender.class);
        when(console.hasPermission("flycredit.admin")).thenReturn(true);
        assertEquals(List.of("add", "diagnostics", "help", "info"),
                commands.onTabComplete(console, command, "flycredit", new String[]{""}));
    }

    @Test void giftSuggestionsRespectVisibilityEligibilityAndSenderPermission() {
        Player eligible = mock(Player.class), hidden = mock(Player.class), blocked = mock(Player.class);
        when(eligible.getName()).thenReturn("Alex");
        when(player.getName()).thenReturn("Sender");
        when(hidden.getName()).thenReturn("Hidden");
        when(eligible.isOnline()).thenReturn(true);
        when(player.canSee(eligible)).thenReturn(true);
        when(player.canSee(blocked)).thenReturn(true);
        when(ranks.canReceive(eligible)).thenReturn(true);
        when(blocked.getName()).thenReturn("Nico");
        doReturn(List.of(player, eligible, hidden, blocked)).when(server).getOnlinePlayers();
        assertEquals(List.of("Alex"), commands.onTabComplete(player, command, "flycredit", new String[]{"give", ""}));
        verify(ranks, never()).canReceive(hidden);
        clearInvocations(ranks, player);
        assertEquals(List.of("Alex"), commands.onTabComplete(player, command, "flycredit", new String[]{"give", "al"}));
        verify(ranks, never()).canReceive(blocked);
        verify(player, never()).canSee(blocked);
        when(player.hasPermission("flycredit.pay")).thenReturn(false);
        assertTrue(commands.onTabComplete(player, command, "flycredit", new String[]{"give", ""}).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"it-IT, false", "it-IT, true", "en-GB, false", "en-GB, true", "fr-FR, true"})
    void helpIsOnePanelWithAColoredClickableRowForEachAvailableCommand(String locale, boolean explicitHelp) {
        boolean italian = locale.startsWith("it");
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        commands.onCommand(player, command, "flycredit", explicitHelp ? new String[]{"help"} : new String[]{});
        Component panel = capture(player);
        var expected = italian ? List.of(
                "FlyCredit",
                "/flycredit <minuti>  ·  Avvia un volo a tempo",
                "/flycredit off  ·  Termina il volo",
                "/flycredit info  ·  Consulta il credito e il tempo di volo",
                "/flycredit give <giocatore> <minuti>  ·  Regala tempo di volo",
                "/flycredit help  ·  Mostra questo elenco")
                : List.of(
                "FlyCredit",
                "/flycredit <minutes>  ·  Start a timed flight",
                "/flycredit off  ·  End your flight",
                "/flycredit info  ·  View your credit and flight time",
                "/flycredit give <player> <minutes>  ·  Give flight time",
                "/flycredit help  ·  Show this list");
        assertEquals(expected, plain(panel).lines().toList());
        Component heading = part(panel, "FlyCredit");
        assertEquals(NamedTextColor.AQUA, heading.color());
        assertEquals(TextDecoration.State.TRUE, heading.decoration(TextDecoration.BOLD));
        var suggestions = List.of("/flycredit ", "/flycredit off", "/flycredit info", "/flycredit give ", "/flycredit help");
        for (int i = 0; i < suggestions.size(); i++) {
            String[] entry = expected.get(i + 1).split("  ·  ");
            Component syntax = part(panel, entry[0]);
            assertEquals(ClickEvent.suggestCommand(suggestions.get(i)), syntax.clickEvent());
            assertEquals(NamedTextColor.AQUA, syntax.color());
            assertEquals(NamedTextColor.GRAY, part(panel, entry[1]).color());
        }
        verify(plugin, never()).getPluginMeta();
        verify(plugin, never()).database();
    }

    @Test void limitedHelpAndCompletionMatchWhenGiftsAreDisabled() {
        var flight = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flight);
        when(ranks.recipientGroups()).thenReturn(Set.of());
        when(player.hasPermission("flycredit.use")).thenReturn(false);
        commands.onCommand(player, command, "fc", new String[]{"help"});
        assertEquals(List.of("FlyCredit", "/flycredit info  ·  View your credit and flight time",
                "/flycredit help  ·  Show this list"), plain(capture(player)).lines().toList());
        assertEquals(List.of("help", "info"), commands.onTabComplete(player, command, "fc", new String[]{""}));
        when(flight.busy(player.getUniqueId())).thenReturn(true);
        assertEquals(List.of("help", "info", "off"), commands.onTabComplete(player, command, "fc", new String[]{""}));
    }

    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-GB"})
    void adminHelpShowsOneInfoRowWithAnOptionalTarget(String locale) {
        boolean italian = locale.startsWith("it");
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        when(player.hasPermission("flycredit.admin")).thenReturn(true);
        commands.onCommand(player, command, "flycredit", new String[]{"help"});
        Component panel = capture(player);
        List<String> lines = plain(panel).lines().toList();
        assertEquals(1, lines.stream().filter(line -> line.startsWith("/flycredit info")).count());
        assertTrue(lines.contains(italian ? "/flycredit info [giocatore]  ·  Consulta credito e tempo di volo"
                : "/flycredit info [player]  ·  View flight credit and usage"));
        assertTrue(lines.contains(italian ? "/flycredit add <giocatore> <minuti>  ·  Assegna credito di volo"
                : "/flycredit add <player> <minutes>  ·  Grant flight credit"));
        assertTrue(lines.contains(italian ? "/flycredit diagnostics  ·  Controlla lo stato del plugin"
                : "/flycredit diagnostics  ·  Check plugin status"));
        assertEquals(ClickEvent.suggestCommand("/flycredit info "),
                part(panel, italian ? "/flycredit info [giocatore]" : "/flycredit info [player]").clickEvent());
    }

    @Test void consoleHelpShowsTheRequiredTargetAndOnlyAvailableCommands() {
        var console = mock(ConsoleCommandSender.class);
        when(console.hasPermission("flycredit.admin")).thenReturn(true);
        commands.onCommand(console, command, "flycredit", new String[]{"help"});
        assertEquals(List.of("FlyCredit",
                "/flycredit info <player>  ·  View a player’s account",
                "/flycredit add <player> <minutes>  ·  Grant flight credit",
                "/flycredit diagnostics  ·  Check plugin status",
                "/flycredit help  ·  Show this list"), plain(capture(console)).lines().toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-US"})
    void protectedCommandsAndAliasesDenyBeforeCheckingUsageOrAmount(String locale) {
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        when(player.hasPermission(anyString())).thenReturn(false);
        var invocations = List.of(new String[]{"flycredit", "add"}, new String[]{"flycreditadd", "Alex", "bad"},
                new String[]{"flycredit", "info", "Alex", "extra"}, new String[]{"flycreditinfo", "Alex"},
                new String[]{"flycredit", "diagnostics", "extra"}, new String[]{"flycredit", "give"},
                new String[]{"flycredit", "send", "Alex", "bad"}, new String[]{"flycredit", "1.60"});
        for (String[] invocation : invocations) {
            when(command.getName()).thenReturn(invocation[0]);
            commands.onCommand(player, command, invocation[0], java.util.Arrays.copyOfRange(invocation, 1, invocation.length));
        }
        String denial = locale.startsWith("it") ? "Non hai accesso a questo comando." : "You don’t have access to this command.";
        verify(player, times(invocations.size())).sendMessage(notice(denial));
        verify(plugin, never()).database();
    }

    @ParameterizedTest
    @CsvSource({"it-IT,1.60,Durata non valida. Controlla il valore e riprova.",
            "en-US,-2,Invalid duration. Check the value and try again.",
            "it-IT,0,La durata deve essere maggiore di zero.",
            "en-US,999999999999999999999999,That duration is too long. Choose a shorter one.",
            "it-IT,abc,Comando o durata non validi. Usa /flycredit help."})
    void invalidInputExplainsTheProblemWithoutExamples(String locale, String input, String expected) {
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        commands.onCommand(player, command, "flycredit", new String[]{input});
        verify(player).sendMessage(notice(expected));
        verify(plugin, never()).flight();
        verify(plugin, never()).database();
    }

    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-US"})
    void diagnosticsUsesOneHeadingAndLocalizedMembershipText(String locale) {
        boolean italian = locale.startsWith("it");
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        when(player.hasPermission("flycredit.admin")).thenReturn(true);
        var manager = mock(PluginManager.class);
        when(ranks.inheritedRecipients()).thenReturn(true);
        when(server.getPluginManager()).thenReturn(manager);
        when(server.getVersion()).thenReturn("Paper 26.3");
        var claims = mock(it.flycredit.integration.ClaimAccess.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.claimAccess()).thenReturn(claims);
        when(claims.guestTypeIds()).thenReturn(List.of("container"));
        commands.onCommand(player, command, "flycredit", new String[]{"diagnostics"});
        String message = plain(capture(player));
        assertEquals(message.indexOf("FlyCredit"), message.lastIndexOf("FlyCredit"));
        assertTrue(message.contains(italian ? "anche gruppi ereditati" : "includes inherited groups"));
        assertTrue(message.contains(italian ? "Diagnostica" : "Diagnostics"));
        assertFalse(message.contains("INHERITED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission", "retired"})
    void aRankLookupCannotOfferPrivateCompletionsAfterAccessChanges(String change) {
        var first = mock(Player.class);
        var second = mock(Player.class);
        when(first.getName()).thenReturn("Alex"); when(second.getName()).thenReturn("Beth");
        when(first.isOnline()).thenReturn(true); when(second.isOnline()).thenReturn(true);
        when(player.canSee(any(Player.class))).thenReturn(true);
        doReturn(List.of(first, second)).when(server).getOnlinePlayers();
        when(ranks.canReceive(first)).thenAnswer(call -> {
            if (change.equals("permission")) doReturn(false).when(player).hasPermission("flycredit.pay");
            else doReturn(null).when(plugin).playtime();
            return true;
        });
        when(ranks.canReceive(second)).thenReturn(true);
        assertTrue(commands.onTabComplete(player, command, "flycredit", new String[]{"give", ""}).isEmpty());
    }

    @Test void anUnavailableChatTransportDoesNotEscalateAHelpRequestToAStorageFault() {
        doThrow(new IllegalStateException("Chat transport unavailable")).when(player).sendMessage(any(Component.class));
        commands.onCommand(player, command, "flycredit", new String[]{"help"});
        verify(plugin, never()).report(any(), any());
    }

    @Test void diagnosticsRechecksAdminAccessAfterCallingTheRankProvider() {
        when(player.hasPermission("flycredit.admin")).thenReturn(true);
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class)); when(server.getVersion()).thenReturn("Paper 26.3");
        when(plugin.claimAccess()).thenReturn(mock(it.flycredit.integration.ClaimAccess.class, withSettings().mockMaker(MockMakers.INLINE)));
        when(ranks.canReceive(player)).thenAnswer(call -> { doReturn(false).when(player).hasPermission("flycredit.admin"); return true; });
        commands.onCommand(player, command, "flycredit", new String[]{"diagnostics"});
        assertEquals("FlyCredit » You don’t have access to this command.", plain(capture(player)));
    }
}
