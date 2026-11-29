package it.flycredit;

import it.flycredit.integration.PlayTimeHook;
import it.flycredit.core.Language;
import it.flycredit.core.Amounts;
import java.nio.file.Path;
import java.util.List;
import net.kyori.adventure.text.Component;
import static it.flycredit.ChatOutput.*;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GiveCommandTest {
    @TempDir Path directory;
    final DatabaseWorker database = new DatabaseWorker();
    final FlyCreditPlugin plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
    final PlayTimeHook ranks = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
    final Command command = mock(Command.class);
    final Player sender = mock(Player.class), recipient = mock(Player.class);
    final UUID from = UUID.randomUUID(), to = UUID.randomUUID();
    final FlyCreditCommands commands = new FlyCreditCommands(plugin);

    @BeforeEach void setup() throws Exception {
        var server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getPlayerExact("Marco")).thenReturn(recipient);
        when(server.getPlayer(from)).thenReturn(sender);
        when(server.getPlayer(to)).thenReturn(recipient);
        when(plugin.playtime()).thenReturn(ranks);
        when(plugin.flight()).thenReturn(mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE)));
        when(plugin.database()).thenReturn(database);
        when(command.getName()).thenReturn("flycredit");
        when(sender.getUniqueId()).thenReturn(from);
        when(sender.getName()).thenReturn("Alex");
        when(recipient.getUniqueId()).thenReturn(to);
        when(recipient.getName()).thenReturn("Marco");
        when(sender.isOnline()).thenReturn(true);
        when(recipient.isOnline()).thenReturn(true);
        when(sender.canSee(recipient)).thenReturn(true);
        when(sender.hasPermission("flycredit.pay")).thenReturn(true);
        when(ranks.recipientGroups()).thenReturn(Set.of("member"));
        when(ranks.canReceive(recipient)).thenReturn(true);
        doAnswer(i -> { i.getArgument(0, Runnable.class).run(); return null; }).when(plugin).onMain(any());
        doCallRealMethod().when(plugin).message(any(), anyString(), any(Object[].class));
        doCallRealMethod().when(plugin).report(any(), any());
        database.open(directory.resolve("gifts.db"));
        database.submit(s -> s.addCredit(from, 300_000, "test")).get(3, TimeUnit.SECONDS);
    }
    @AfterEach void close() throws Exception { database.close(); }

    @Test void aRecipientWhoReconnectsBeforeCommitGetsOneConfirmationOnTheNewConnection() throws Exception {
        var posted = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { posted.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        var reconnected = mock(Player.class);
        when(reconnected.locale()).thenReturn(Locale.ITALY);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
        var ready = posted.poll(3, TimeUnit.SECONDS);
        assertNotNull(ready);
        when(recipient.isOnline()).thenReturn(false);
        when(plugin.getServer().getPlayer(to)).thenReturn(reconnected);
        ready.run();
        verify(recipient, never()).sendMessage(any(Component.class));
        verify(reconnected).sendMessage(notice(Language.ITALIAN.text("transfer.received", "Alex", "1m 00s")));
        assertEquals(60_000, database.critical(s -> s.account(to).received()).join());
    }

    @ParameterizedTest
    @CsvSource({"en-US,it-IT,ENGLISH,ITALIAN", "it-CH,fr-FR,ITALIAN,ENGLISH"})
    void giveTransfersCreditAndNotifiesEachPlayerInTheirClientLanguage(
            String senderLocale, String recipientLocale, Language senderLanguage, Language recipientLanguage) throws Exception {
        when(sender.locale()).thenReturn(Locale.forLanguageTag(senderLocale));
        when(recipient.locale()).thenReturn(Locale.forLanguageTag(recipientLocale));
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "2"});
        database.critical(s -> null).get(3, TimeUnit.SECONDS);
        assertEquals(180_000L, database.submit(s -> s.account(from).available()).get(3, TimeUnit.SECONDS));
        assertEquals(120_000L, database.submit(s -> s.account(to).available()).get(3, TimeUnit.SECONDS));
        verify(sender, timeout(3000)).sendMessage(notice(senderLanguage.text("transfer.sent", "Marco", Amounts.format(120_000))));
        verify(recipient, timeout(3000)).sendMessage(notice(recipientLanguage.text("transfer.received", "Alex", Amounts.format(120_000))));
        verify(ranks).canReceive(recipient);
    }
    @Test void previousSenderPermissionStillControlsGive() throws Exception {
        when(sender.hasPermission("flycredit.pay")).thenReturn(false);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "2"});
        verify(sender).sendMessage(notice("You don’t have access to this command."));
        assertEquals(300_000L, database.submit(s -> s.account(from).available()).get(3, TimeUnit.SECONDS));
    }
    @ParameterizedTest
    @ValueSource(strings = {"disconnect", "reconnect", "hidden", "permission", "senderGone"})
    void eligibilityChangesDuringRankResolutionCannotMoveCredit(String change) throws Exception {
        Server server = plugin.getServer();
        when(ranks.canReceive(recipient)).thenAnswer(call -> {
            switch (change) {
                case "disconnect" -> when(server.getPlayer(to)).thenReturn(null);
                case "reconnect" -> when(server.getPlayer(to)).thenReturn(mock(Player.class));
                case "hidden" -> when(sender.canSee(recipient)).thenReturn(false);
                case "permission" -> when(sender.hasPermission("flycredit.pay")).thenReturn(false);
                case "senderGone" -> when(server.getPlayer(from)).thenReturn(null);
                default -> throw new AssertionError(change);
            }
            return true;
        });
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
        assertEquals(300_000, database.critical(s -> s.account(from).available()).join());
        assertEquals(0, database.critical(s -> s.account(to).received()).join());
        verify(recipient, never()).sendMessage(any(Component.class));
        verify(plugin, never()).failClosed(any());
    }

    @Test void restartingDuringRankLookupCannotUseTheNextServersBalanceOrLeaveAGiftPending() throws Exception {
        var next = new DatabaseWorker();
        try {
            next.open(directory.resolve("next-gifts.db"));
            next.submit(s -> s.addCredit(from, 180_000, "new")).join();
            when(ranks.canReceive(recipient)).thenAnswer(call -> { when(plugin.database()).thenReturn(next); return true; });
            commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
            assertEquals(180_000, next.critical(s -> s.account(from).available()).join());
            assertEquals(300_000, database.critical(s -> s.account(from).available()).join());
            verify(recipient, never()).sendMessage(any(Component.class));
            verify(plugin).message(sender, "error.busy");
            var reconnected = mock(Player.class);
            when(reconnected.getUniqueId()).thenReturn(from); when(reconnected.getName()).thenReturn("Alex");
            when(reconnected.isOnline()).thenReturn(true);
            when(reconnected.hasPermission("flycredit.pay")).thenReturn(true);
            when(reconnected.canSee(recipient)).thenReturn(true);
            when(plugin.getServer().getPlayer(from)).thenReturn(reconnected);
            doReturn(true).when(ranks).canReceive(recipient);
            commands.onCommand(reconnected, command, "flycredit", new String[]{"give", "Marco", "1"});
            assertEquals(120_000, next.critical(s -> s.account(from).available()).join());
        } finally { next.close(); }
    }

    @Test void completionSuggestsGiveAsTheTransferCommand() {
        assertEquals(List.of("give"), commands.onTabComplete(sender, command, "flycredit", new String[]{"g"}));
        assertFalse(commands.onTabComplete(sender, command, "flycredit", new String[]{""}).contains("pay"));
    }
    @Test void ineligibleRecipientDoesNotDebitTheSender() throws Exception {
        when(ranks.canReceive(recipient)).thenReturn(false);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "2"});
        verify(sender).sendMessage(notice(Language.ENGLISH.text("transfer.group")));
        assertEquals(300_000L, database.submit(s -> s.account(from).available()).get(3, TimeUnit.SECONDS));
    }
    @Test void emptyAllowlistDisablesGiftsWithoutDebitingOrNotifyingTheRecipient() throws Exception {
        when(ranks.recipientGroups()).thenReturn(Set.of());
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "2"});
        verify(sender).sendMessage(notice("Gifts are disabled on this server."));
        verify(ranks, never()).canReceive(any());
        verify(recipient, never()).sendMessage(any(Component.class));
        assertEquals(300_000L, database.submit(s -> s.account(from).available()).get(3, TimeUnit.SECONDS));
        assertEquals(0L, database.submit(s -> s.account(to).available()).get(3, TimeUnit.SECONDS));
    }

    @Test void aOneMinuteGiftHasAnExactCompactDuration() {
        when(sender.locale()).thenReturn(Locale.ITALY);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
        verify(sender, timeout(3000)).sendMessage(notice(Language.ITALIAN.text("transfer.sent", "Marco",
                Amounts.format(60_000))));
        verify(recipient, timeout(3000)).sendMessage(notice("Received 1m 00s from Alex."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.54", "1,54"})
    void giveMovesExactlyOneMinuteAndFiftyFourSeconds(String amount) throws Exception {
        when(sender.locale()).thenReturn(Locale.ITALY);
        when(recipient.locale()).thenReturn(Locale.FRENCH);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", amount});

        verify(sender, timeout(3000)).sendMessage(notice(Language.ITALIAN.text("transfer.sent", "Marco",
                Amounts.format(114_000))));
        verify(recipient, timeout(3000)).sendMessage(notice("Received 1m 54s from Alex."));
        var debit = database.submit(s -> s.account(from)).get(3, TimeUnit.SECONDS);
        var credit = database.submit(s -> s.account(to)).get(3, TimeUnit.SECONDS);
        assertEquals(186_000, debit.available());
        assertEquals(114_000, debit.sent());
        assertEquals(114_000, credit.available());
        assertEquals(114_000, credit.received());
    }

    @Test void invalidSecondsLeaveBothBalancesAlone() throws Exception {
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1,60"});
        verify(sender).sendMessage(notice(Language.ENGLISH.text("amount.format")));
        verify(recipient, never()).sendMessage(any(Component.class));
        assertEquals(300_000, database.submit(s -> s.account(from).available()).get(3, TimeUnit.SECONDS));
        assertEquals(0, database.submit(s -> s.account(to).available()).get(3, TimeUnit.SECONDS));
    }

    @Test void anAsyncBalanceErrorUsesTheSenderLanguage() throws Exception {
        when(sender.locale()).thenReturn(Locale.ITALY);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "6"});
        verify(sender, timeout(3000)).sendMessage(notice(Language.ITALIAN.text("transfer.insufficient", "5m 00s")));
        verify(recipient, never()).sendMessage(any(Component.class));
        assertEquals(300_000L, database.submit(s -> s.account(from).available()).get(3, TimeUnit.SECONDS));
    }

    @Test void italianHelpKeepsGiveExecutableAndLocalizesItsArguments() {
        when(sender.locale()).thenReturn(Locale.ITALY);
        commands.onCommand(sender, command, "flycredit", new String[]{"help"});
        Component panel = capture(sender);
        assertTrue(plain(panel).contains("/flycredit give <giocatore> <minuti>"));
        assertEquals(net.kyori.adventure.text.event.ClickEvent.suggestCommand("/flycredit give "),
                part(panel, "/flycredit give <giocatore> <minuti>").clickEvent());
        assertEquals(List.of("give"), commands.onTabComplete(sender, command, "flycredit", new String[]{"g"}));
    }

    @Test void aCommittedGiftStillNotifiesTheRecipientWhenTheSendersChatCloses() throws Exception {
        doThrow(new IllegalStateException("Closed chat channel")).when(sender).sendMessage(any(Component.class));
        when(recipient.locale()).thenReturn(Locale.ITALY);
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1.54"});
        database.critical(s -> null).get(3, TimeUnit.SECONDS);
        verify(recipient, timeout(1000)).sendMessage(notice(Language.ITALIAN.text("transfer.received", "Alex", "1m 54s")));
        assertEquals(186_000, database.critical(s -> s.account(from).available()).join());
        assertEquals(114_000, database.critical(s -> s.account(to).received()).join());
        verify(plugin, never()).failClosed(any());
    }

    @Test void replacingTheRankProviderDuringAcceptanceLeavesBothBalancesIntact() throws Exception {
        var replacement = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
        when(ranks.canReceive(recipient)).thenAnswer(call -> { doReturn(replacement).when(plugin).playtime(); return true; });
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
        assertEquals(300_000, database.critical(s -> s.account(from).available()).join());
        assertEquals(0, database.critical(s -> s.account(to).available()).join());
        verify(recipient, never()).sendMessage(any(Component.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"recipientLeft", "senderLeft", "nameChange"})
    void onlyCurrentOnlineParticipantsCanCompleteAGift(String change) throws Exception {
        if (change.equals("recipientLeft")) doReturn(false).when(recipient).isOnline();
        if (change.equals("senderLeft")) doReturn(false).when(sender).isOnline();
        if (change.equals("nameChange")) doAnswer(call -> {
            doReturn(false).when(sender).hasPermission("flycredit.pay"); return "Marco";
        }).when(recipient).getName();
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
        var balance = database.critical(s -> s.account(from)).get(3, TimeUnit.SECONDS);
        assertEquals(300_000, balance.available());
        assertEquals(0, balance.sent());
        verify(plugin).message(sender, change.equals("recipientLeft") ? "transfer.offline" : "command.permission");
    }

    @Test void aGiftCommittedToThePreviousDatabaseCannotAnnounceNewServerBalances() throws Exception {
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        commands.onCommand(sender, command, "flycredit", new String[]{"give", "Marco", "1"});
        var delayed = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(delayed);
        doReturn(mock(DatabaseWorker.class, withSettings().mockMaker(MockMakers.INLINE))).when(plugin).database();
        delayed.run();
        verify(sender, never()).sendMessage(any(Component.class));
        verify(recipient, never()).sendMessage(any(Component.class));
        assertEquals(60_000, database.critical(s -> s.account(to).received()).join());
    }
}
