/*
 * This file is part of DiscordSRV, licensed under the GPLv3 License
 * Copyright (c) 2016-2026 Austin "Scarsz" Shapiro, Henri "Vankka" Schubin and DiscordSRV contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.discordsrv.common.messageforwarding.discord;

import com.discordsrv.api.channel.GameChannel;
import com.discordsrv.api.component.MinecraftComponent;
import com.discordsrv.api.discord.entity.DiscordUser;
import com.discordsrv.api.discord.entity.channel.DiscordGuildMessageChannel;
import com.discordsrv.api.discord.entity.channel.DiscordMessageChannel;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage;
import com.discordsrv.api.discord.entity.message.SendableDiscordMessage;
import com.discordsrv.api.eventbus.EventBus;
import com.discordsrv.api.eventbus.EventPriorities;
import com.discordsrv.api.events.discord.message.DiscordMessageDeleteEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageReceiveEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageUpdateEvent;
import com.discordsrv.api.events.message.post.discord.DiscordChatMessagePostEvent;
import com.discordsrv.api.events.message.postprocess.discord.DiscordChatMessagePostProcessEvent;
import com.discordsrv.api.events.message.preprocess.discord.DiscordChatMessagePreProcessEvent;
import com.discordsrv.api.player.DiscordSRVPlayer;
import com.discordsrv.api.task.Task;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.MockDiscordSRV;
import com.discordsrv.common.config.main.channels.base.BaseChannelConfig;
import com.discordsrv.common.config.main.channels.base.ChannelConfig;
import com.discordsrv.common.config.main.generic.DestinationConfig;
import com.discordsrv.common.core.eventbus.EventBusImpl;
import com.discordsrv.common.core.scheduler.Scheduler;
import com.discordsrv.common.feature.console.Console;
import com.discordsrv.common.feature.messageforwarding.discord.DiscordMessageMirroringModule;
import com.discordsrv.common.feature.messageforwarding.discord.DiscordToMinecraftChatModule;
import com.discordsrv.common.helper.ChannelConfigHelper;
import com.discordsrv.common.helper.DestinationLookupHelper;
import com.discordsrv.common.helper.TestHelper;
import com.discordsrv.common.util.ComponentUtil;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.regex.Pattern;

import static com.discordsrv.common.messageforwarding.MessageTestFixtures.fake;
import static org.junit.jupiter.api.Assertions.*;

class DiscordChatDeliveryTest {

    private final MockDiscordSRV mock = MockDiscordSRV.getInstance();
    private final EventBus events = new EventBusImpl(mock);
    private final Map<GameChannel, BaseChannelConfig> channels = new LinkedHashMap<>();
    private final List<String> delivered = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private DiscordSRVPlayer disconnected;
    private boolean rejectChannelSend;
    private boolean rejectConsoleSend;
    private final List<DiscordChatMessagePostEvent> posts = new ArrayList<>();
    private final List<String> mirrored = new ArrayList<>();
    private final List<DestinationConfig> lookups = new ArrayList<>();
    private final List<Timer> timers = new ArrayList<>();
    private Runnable whileResolving = () -> {};
    private Runnable whileScheduling = () -> {};
    private final Scheduler scheduler = fake(Scheduler.class, Map.of("runLater", args -> {
        Timer timer = new Timer((Runnable) args[0], (Duration) args[1]);
        timers.add(timer);
        whileScheduling.run();
        return timer.future;
    }));
    private final Console console = fake(Console.class, Map.of("sendMessage", args -> {
        if (rejectConsoleSend) {
            throw new IllegalStateException("Console unavailable");
        }
        return logged.add(PlainTextComponentSerializer.plainText().serialize((Component) args[0]));
    }));
    private final DiscordSRV server = fake(DiscordSRV.class, Map.of(
            "isReady", args -> true,
            "logger", args -> mock.logger(),
            "eventBus", args -> events,
            "console", args -> console,
            "scheduler", args -> scheduler,
            "componentFactory", args -> mock.componentFactory(),
            "placeholderService", args -> mock.placeholderService(),
            "destinations", args -> this.destinations,
            "caffeineBuilder", args -> Caffeine.newBuilder().executor(Runnable::run),
            "channelConfig", args -> this.configs
    ));
    private final ChannelConfigHelper configs = new TestChannels();
    private final DiscordToMinecraftChatModule module = new DiscordToMinecraftChatModule(server);
    private final DiscordMessageChannel source = fake(DiscordMessageChannel.class, Map.of("getId", args -> 10L));
    private final DiscordUser author = fake(DiscordUser.class, Map.of(
            "getId", args -> 20L, "isBot", args -> false, "getEffectiveAvatarUrl", args -> "https://example.invalid/avatar"
    ));
    private final DestinationLookupHelper destinations = new DestinationLookupHelper(server) {
        @Override
        public Task<LookupResult> lookupDestination(
                DestinationConfig config, boolean allowRequests, boolean failIfAnyErrors, Object... context
        ) {
            lookups.add(config);
            return Task.completed(new LookupResult(config.channelIds.stream().map(DiscordChatDeliveryTest.this::mirror).toList(), List.of()));
        }
    };

    // The event bus needs public access to the helper's inherited listener methods.
    public class TestChannels extends ChannelConfigHelper {
        TestChannels() {
            super(server);
        }

        @Override
        public Map<GameChannel, BaseChannelConfig> resolve(DiscordMessageChannel channel) {
            whileResolving.run();
            return channels;
        }

        @Override
        public BaseChannelConfig resolve(GameChannel gameChannel) {
            return channels.get(gameChannel);
        }
    }

    @BeforeEach
    void subscribe() {
        // EventBusImpl logs and catches listener failures. Make them visible to the test too.
        TestHelper.set(error -> fail("Unexpected listener failure", error));
        module.enableModule();
        events.subscribe(DiscordChatMessagePostEvent.class, posts::add);
    }

    @AfterEach
    void unsubscribe() {
        TestHelper.set(null);
        module.disableModule();
    }

    @Test
    void overlappingDiscordMirrorsSendOnlyOnceAcrossImmediateAndDelayedGameChannels() {
        channel("one").destination.channelIds.addAll(List.of(40L, 41L));
        channel("two").destination.channelIds.addAll(List.of(41L, 42L));
        ChannelConfig third = channel("three");
        third.discordToMinecraft.delayMillis = 100L;
        third.destination.channelIds.add(42L);
        events.subscribe(new DiscordMessageMirroringModule(server));

        receive("content");
        fire(100);

        assertEquals(List.of("one: content", "two: content", "three: content"), delivered);
        assertEquals(List.of("40: content", "41: content", "42: content"), mirrored);
    }

    @Test
    void channelsWithoutMirrorTargetsDoNotRepeatAllLookupsPerGameChannel() {
        ChannelConfig one = channel("one");
        ChannelConfig two = channel("two");
        one.destination.channelIds.add(source.getId());
        two.destination.channelIds.add(source.getId());
        two.discordToMinecraft.delayMillis = 200L;
        events.subscribe(new DiscordMessageMirroringModule(server));

        receive("content");
        fire(200);

        assertEquals(List.of("one: content", "two: content"), delivered);
        assertTrue(mirrored.isEmpty());
        assertEquals(List.of(one.destination, two.destination), lookups);
    }

    @Test
    void cancelledPreProcessEventDoesNotTriggerMirroring() {
        channel("one").destination.channelIds.add(40L);
        events.subscribe(new DiscordMessageMirroringModule(server));
        events.subscribe(DiscordChatMessagePreProcessEvent.class, event -> event.setCancelled(true));

        receive("cancel");

        assertTrue(delivered.isEmpty());
        assertTrue(mirrored.isEmpty());
    }

    @Test
    void immediateDestinationsCanEditOrCancelIndependently() {
        channel("changed");
        channel("disabled").discordToMinecraft.enabled = false;
        channel("cancelled");
        channel("other").discordToMinecraft.delayMillis = -1L;
        events.subscribe(DiscordChatMessagePreProcessEvent.class, event -> {
            switch (event.getGameChannel().getChannelName()) {
                case "changed" -> event.setContent("edited");
                case "cancelled" -> event.setCancelled(true);
            }
        });

        receive("original");

        assertEquals(List.of("changed: edited", "other: original"), delivered);
        assertEquals(List.of("changed", "other"), posts.stream().map(post -> post.getChannel().getChannelName()).toList());
        assertTrue(timers.isEmpty());
    }

    @Test
    void delayedChannelsUseTheirOwnDeadlinesAndTheLatestEditAtEachDeadline() {
        channel("slow").discordToMinecraft.delayMillis = 300L;
        channel("fast").discordToMinecraft.delayMillis = 100L;
        channel("alsoSlow").discordToMinecraft.delayMillis = 300L;
        receive("first");

        events.publish(new DiscordMessageUpdateEvent(null, source, message("second")));
        fire(100);
        assertEquals(List.of("fast: second"), delivered);

        events.publish(new DiscordMessageUpdateEvent(null, source, message("third")));
        fire(300);
        assertEquals(List.of("fast: second", "slow: third", "alsoSlow: third"), delivered);
        assertEquals(3, posts.size());
    }

    @Test
    void mixedDelaysKeepImmediateCopiesAndCancelOnlyOutstandingDestinations() {
        channel("now");
        channel("soon").discordToMinecraft.delayMillis = 100L;
        channel("later").discordToMinecraft.delayMillis = 200L;
        channel("last").discordToMinecraft.delayMillis = 300L;
        receive("first");
        assertEquals(List.of("now: first"), delivered);

        events.publish(new DiscordMessageDeleteEvent(null, source, 31L));
        events.publish(new DiscordMessageUpdateEvent(null, source, message("edited")));
        fire(100);
        delete();

        assertEquals(List.of("now: first", "soon: edited"), delivered);
        assertEquals(2, timers.stream().filter(timer -> timer.cancelled).count());
        // Run the callbacks anyway, as if already dequeued by the scheduler.
        fire(200);
        fire(300);
        assertEquals(2, posts.size());
    }

    @Test
    void editsAndDeletesDuringChannelLookupAreNotLost() {
        channel("chat").discordToMinecraft.delayMillis = 100L;
        whileResolving = () -> events.publish(new DiscordMessageUpdateEvent(null, source, message("edited")));
        receive("first");
        fire(100);

        whileResolving = this::delete;
        receive("removed");
        fire(100);

        assertEquals(List.of("chat: edited"), delivered);
    }

    @Test
    void deletionDuringSchedulingCancelsEvenTheFutureThatHasNotReturnedYet() {
        channel("one").discordToMinecraft.delayMillis = 100L;
        channel("two").discordToMinecraft.delayMillis = 200L;
        whileScheduling = this::delete;

        receive("removed");

        assertFalse(timers.isEmpty());
        assertTrue(timers.stream().allMatch(timer -> timer.cancelled));
        fire(100);
        fire(200);
        assertTrue(delivered.isEmpty());
    }

    @Test
    void timersFinishingOrBeingRejectedDuringRegistrationDoNotBlockOtherChannels() {
        channel("early").discordToMinecraft.delayMillis = 1L;
        channel("rejected").discordToMinecraft.delayMillis = 2L;
        channel("now");
        channel("later").discordToMinecraft.delayMillis = 100L;
        whileScheduling = () -> {
            Timer timer = timers.getLast();
            if (timer.delay.toMillis() == 1) {
                timer.callback.run();
            } else if (timer.delay.toMillis() == 2) {
                throw new RejectedExecutionException("Scheduler stopped");
            }
        };

        receive("first");
        fire(100);
        assertEquals(List.of("early: first", "now: first", "later: first"), delivered);

        // Reusing the synthetic key checks that the completed and rejected timers were both released.
        receive("second");
        assertEquals("now: second", delivered.getLast());
    }

    @Test
    void disablingAndReenablingCannotReviveOldTimersOrConsumeNewMessages() {
        channel("chat").discordToMinecraft.delayMillis = 100L;
        receive("old");
        Timer old = timers.getFirst();
        module.disableModule();
        module.enableModule();
        receive("new");

        old.callback.run();
        assertTrue(delivered.isEmpty());
        assertTrue(old.cancelled);
        timers.getLast().callback.run();
        assertEquals(List.of("chat: new"), delivered);
    }

    @Test
    void preProcessEditsAreFilteredAndUsedForBothConsolePlaceholders() {
        ChannelConfig config = channel("chat");
        config.discordToMinecraft.contentRegexFilters.put(Pattern.compile("cat"), "dog");
        events.subscribe(DiscordChatMessagePreProcessEvent.class, EventPriorities.EARLY,
                event -> event.setContent("a c\u0001at"));

        receive("original");

        assertEquals(List.of("chat: a dog"), delivered);
        assertEquals(List.of("a dog | chat: a dog"), logged);
        assertEquals("original", posts.getFirst().getPreEvent().getPreEvent().getMessage().getContent());
    }

    @Test
    void clearingTextOrReceivingNoContentDoesNotForwardTheOriginal() {
        channel("chat");
        events.subscribe(DiscordChatMessagePreProcessEvent.class, EventPriorities.EARLY, event -> {
            if (event.getContent() != null) {
                event.setContent("");
            }
        });

        receive("original");
        receive(null);

        assertTrue(delivered.isEmpty());
        assertTrue(logged.isEmpty());
        assertTrue(posts.isEmpty());
    }

    @Test
    void listenersRegisteredAfterTheModuleCanCancelOrHandleTheMessage() {
        channel("chat");
        events.subscribe(DiscordChatMessagePreProcessEvent.class, event -> {
            if ("cancel".equals(event.getContent())) {
                event.setCancelled(true);
            } else {
                event.markAsProcessed();
            }
        });

        receive("cancel");
        receive("handled");

        assertTrue(delivered.isEmpty());
        assertTrue(logged.isEmpty());
        assertTrue(posts.isEmpty());
    }

    @Test
    void postProcessCancellationCompletesWithoutDeliveryOrListenerErrors() {
        channel("chat");
        events.subscribe(DiscordChatMessagePostProcessEvent.class, event -> event.setCancelled(true));

        receive("cancel");

        assertTrue(delivered.isEmpty());
        assertTrue(logged.isEmpty());
        assertTrue(posts.isEmpty());
    }

    @Test
    void aFailedChatVisibilityCheckSkipsOnlyThatPlayer() {
        DiscordSRVPlayer unavailable = fake(DiscordSRVPlayer.class, Map.of("isChatVisible", args -> {
            throw new IllegalStateException("Player disconnected");
        }));
        DiscordSRVPlayer visible = player(true);
        channel("chat", List.of(unavailable, visible, player(false)));

        receive("content");

        assertEquals(List.of(visible), posts.getFirst().getPreEvent().getRecipients());
        assertEquals(List.of(visible), posts.getFirst().getRecipients());
    }

    @Test
    void aPostEventKeepsTheRecipientsThatWereActuallySentTheMessage() {
        DiscordSRVPlayer recipient = player(true);
        channel("chat", List.of(recipient));
        receive("content");

        DiscordChatMessagePostEvent post = posts.getFirst();
        post.getPreEvent().getRecipients().clear();

        assertEquals(List.of(recipient), post.getRecipients());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedTranslationsAndPlayerSendsDoNotPreventLaterDeliveries(boolean translationFails) {
        DiscordSRVPlayer first = player(true);
        DiscordSRVPlayer failed = player(true);
        DiscordSRVPlayer last = player(true);
        channel("chat", List.of(first, failed, last));
        if (!translationFails) {
            disconnected = failed;
        }
        events.subscribe(DiscordChatMessagePostProcessEvent.class, event -> {
            event.setMessage(ComponentUtil.toAPI(Component.translatable("discordsrv.test.message")));
            event.registerTranslator("test", (component, recipient) -> {
                if (translationFails && recipient == failed) {
                    throw new IllegalStateException("Translation unavailable");
                }
                return ComponentUtil.fromPlain(recipient == first ? "first" : recipient == last ? "last" : "generic");
            });
        });

        receive("content");

        assertEquals(List.of("generic", "first", "last"), delivered);
        assertEquals(1, posts.size());
        assertEquals(List.of(first, last), posts.getFirst().getRecipients());
        assertEquals(List.of(first, failed, last), posts.getFirst().getPreEvent().getRecipients());
    }

    @Test
    void consoleFailureDoesNotBlockDirectRecipientsOrThePostEvent() {
        DiscordSRVPlayer recipient = player(true);
        channel("chat", List.of(recipient));
        rejectConsoleSend = true;

        receive("content");

        assertEquals(List.of("chat: content", "chat: content"), delivered);
        assertEquals(List.of(recipient), posts.getFirst().getRecipients());
    }

    @Test
    void independentDirectRecipientsCanStillReceiveWhenChannelSendingFails() {
        DiscordSRVPlayer recipient = player(true);
        channel("chat", List.of(recipient));
        rejectChannelSend = true;

        receive("content");

        assertEquals(List.of("chat: content"), delivered);
        assertEquals(List.of(recipient), posts.getFirst().getRecipients());
    }

    @Test
    void noPostEventWhenBothChannelAndDirectSendsFail() {
        disconnected = player(true);
        channel("chat", List.of(disconnected));
        rejectChannelSend = true;

        receive("content");

        assertTrue(delivered.isEmpty());
        assertTrue(posts.isEmpty());
    }

    @Test
    void postEventAndConsoleMatchGenericDeliveryWhilePlayersGetTheirOwnTranslations() {
        DiscordSRVPlayer visible = player(true);
        DiscordSRVPlayer hidden = player(false);
        DiscordSRVPlayer removed = player(true);
        channel("chat", List.of(visible, hidden, removed));
        events.subscribe(DiscordChatMessagePostProcessEvent.class, event -> {
            event.getRecipients().remove(removed);
            event.setMessage(ComponentUtil.toAPI(Component.translatable("discordsrv.test.message")));
            event.registerTranslator("test", (component, recipient) ->
                    ComponentUtil.fromPlain(recipient == visible ? "personal" : "generic"));
        });

        receive("content");

        assertEquals(1, posts.size());
        assertAll(
                () -> assertEquals(List.of("generic", "personal"), delivered),
                () -> assertEquals(List.of("content | generic"), logged),
                () -> assertEquals("generic", posts.getFirst().getMessage().asPlainString()),
                () -> assertEquals(List.of(visible), posts.getFirst().getRecipients())
        );
    }

    private DiscordSRVPlayer player(boolean visible) {
        return fake(DiscordSRVPlayer.class, Map.of("isChatVisible", args -> visible));
    }

    private DiscordGuildMessageChannel mirror(long id) {
        SelfMember self = fake(SelfMember.class, Map.of("hasPermission", args -> true));
        Guild guild = fake(Guild.class, Map.of("getSelfMember", args -> self));
        GuildMessageChannel jda = fake(GuildMessageChannel.class, Map.of("getGuild", args -> guild));
        DiscordMessageChannel channel = fake(DiscordMessageChannel.class, Map.of("getId", args -> id));
        return fake(DiscordGuildMessageChannel.class, Map.of(
                "getId", args -> id,
                "getAsJDAMessageChannel", args -> jda,
                "sendMessage", args -> {
                    mirrored.add(id + ": " + ((SendableDiscordMessage) args[0]).getContent());
                    return Task.completed(fake(ReceivedDiscordMessage.class, Map.of(
                            "getId", ignored -> id + 100L,
                            "getChannel", ignored -> channel,
                            "isWebhookMessage", ignored -> true
                    )));
                }
        ));
    }

    private ChannelConfig channel(String name) {
        return channel(name, null);
    }

    private ChannelConfig channel(String name, List<DiscordSRVPlayer> recipients) {
        GameChannel channel = fake(GameChannel.class, Map.of(
                "getOwnerName", args -> "test",
                "getChannelName", args -> name,
                "getRecipients", args -> recipients,
                "sendMessage", args -> {
                    if (rejectChannelSend) {
                        throw new IllegalStateException("Channel unavailable");
                    }
                    return delivered.add(((MinecraftComponent) args[0]).asPlainString());
                },
                "sendMessageToPlayer", args -> {
                    if (args[0] == disconnected) {
                        throw new IllegalStateException("Player disconnected");
                    }
                    return delivered.add(((MinecraftComponent) args[1]).asPlainString());
                }
        ));
        ChannelConfig config = new ChannelConfig();
        config.mirroring.usernameFormat = "Mirror";
        config.discordToMinecraft.format = name + ": %message%";
        config.discordToMinecraft.consoleFormat = "%message% | %formatted_message%";
        channels.put(channel, config);
        return config;
    }

    private void receive(String content) {
        events.publish(new DiscordMessageReceiveEvent(null, source, message(content)));
    }

    private void delete() {
        events.publish(new DiscordMessageDeleteEvent(null, source, 30L));
    }

    private void fire(long millis) {
        timers.stream().filter(timer -> timer.delay.toMillis() == millis).forEach(timer -> timer.callback.run());
    }

    private static class Timer {
        final Runnable callback;
        final Duration delay;
        boolean cancelled;
        final ScheduledFuture<?> future = fake(ScheduledFuture.class, Map.of("cancel", args -> cancelled = true));

        Timer(Runnable callback, Duration delay) {
            this.callback = callback;
            this.delay = delay;
        }
    }

    private ReceivedDiscordMessage message(String content) {
        return fake(ReceivedDiscordMessage.class, Map.ofEntries(
                Map.entry("getChannel", args -> source),
                Map.entry("getId", args -> 30L),
                Map.entry("getContent", args -> content),
                Map.entry("getAuthor", args -> author),
                Map.entry("getMember", args -> null),
                Map.entry("getGuild", args -> null),
                Map.entry("getAttachments", args -> List.of()),
                Map.entry("getEmbeds", args -> List.of()),
                Map.entry("getReplyingTo", args -> null),
                Map.entry("getMentionedUsers", args -> Set.of()),
                Map.entry("getMentionedMembers", args -> Set.of()),
                Map.entry("isWebhookMessage", args -> false),
                Map.entry("isFromSelf", args -> false)
        ));
    }
}
