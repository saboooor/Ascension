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

package com.discordsrv.common.messageforwarding.game;

import com.discordsrv.api.discord.entity.channel.DiscordGuildMessageChannel;
import com.discordsrv.api.discord.entity.guild.DiscordGuild;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage;
import com.discordsrv.api.discord.entity.message.SendableDiscordMessage;
import com.discordsrv.api.eventbus.EventBus;
import com.discordsrv.api.events.message.post.game.AbstractGameMessagePostEvent;
import com.discordsrv.api.events.message.post.game.DeathMessagePostEvent;
import com.discordsrv.api.events.message.post.game.GameChatMessagePostEvent;
import com.discordsrv.api.events.message.postprocess.game.GameChatMessagePostProcessEvent;
import com.discordsrv.api.events.message.preprocess.game.DeathMessagePreProcessEvent;
import com.discordsrv.api.events.message.preprocess.game.GameChatMessagePreProcessEvent;
import com.discordsrv.api.task.Task;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.MockDiscordSRV;
import com.discordsrv.common.abstraction.player.IPlayer;
import com.discordsrv.common.config.main.channels.MinecraftToDiscordChatConfig;
import com.discordsrv.common.config.main.channels.server.DeathMessageConfig;
import com.discordsrv.common.core.eventbus.EventBusImpl;
import com.discordsrv.common.feature.channel.global.GlobalChannel;
import com.discordsrv.common.feature.messageforwarding.game.DeathMessageModule;
import com.discordsrv.common.feature.messageforwarding.game.MinecraftToDiscordChatModule;
import com.discordsrv.common.util.ComponentUtil;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class GameMessageDeliveryTest {

    // Use the project's formatter, but keep events and lookups isolated from any full-boot tests.
    private final MockDiscordSRV mock = MockDiscordSRV.getInstance();
    private final EventBus events = new EventBusImpl(mock);
    private final DiscordSRV discordSRV = fake(DiscordSRV.class, Map.of(
            "logger", args -> mock.logger(),
            "placeholderService", args -> mock.placeholderService(),
            "eventBus", args -> events,
            "linkProvider", args -> null,
            "getModule", args -> null
    ));
    private final IPlayer player = fake(IPlayer.class, Map.of("hasPermission", args -> false));
    private final Set<GuildMessageChannel> denied = new HashSet<>();
    private final DiscordGuild guild = guild(1);
    private final List<AbstractGameMessagePostEvent<?>> posts = new ArrayList<>();

    GameMessageDeliveryTest() {
        events.subscribe(AbstractGameMessagePostEvent.class, posts::add);
    }

    @Test
    void chatReportsDeliveredCopiesOncePerGuildAfterItsLastSendSettles() {
        ReceivedDiscordMessage fast = fake(ReceivedDiscordMessage.class, Map.of());
        ReceivedDiscordMessage slow = fake(ReceivedDiscordMessage.class, Map.of());
        ReceivedDiscordMessage other = fake(ReceivedDiscordMessage.class, Map.of());
        Task<ReceivedDiscordMessage> pending = new Task<>();
        Task<ReceivedDiscordMessage> failing = new Task<>();
        RuntimeException failure = new IllegalStateException("send failed");

        Task<Void> result = chat(
                channel(guild, message -> Task.completed(fast)),
                channel(guild, message -> failing),
                channel(guild, message -> pending),
                channel(guild(2), message -> Task.completed(other))
        );
        var postsAtCompletion = result.getFuture().handle((ignored, error) -> List.copyOf(posts));

        assertEquals(1, posts.size());
        assertEquals(Set.of(other), posts.getFirst().getDiscordMessage().getMessages());
        failing.completeExceptionally(failure);
        assertFalse(result.isDone());
        assertEquals(1, posts.size());
        pending.complete(slow);

        assertTrue(result.isFailed());
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(2, posts.size());
        assertEquals(posts, postsAtCompletion.join());
        assertInstanceOf(GameChatMessagePostEvent.class, posts.getLast());
        assertEquals(Set.of(fast, slow), posts.getLast().getDiscordMessage().getMessages());
    }

    @Test
    void synchronousFailureDoesNotPreventLaterGameNotifications() {
        RuntimeException failure = new IllegalArgumentException("send rejected");
        ReceivedDiscordMessage sent = fake(ReceivedDiscordMessage.class, Map.of());
        DeathMessagePreProcessEvent event = new DeathMessagePreProcessEvent(
                null, player, ComponentUtil.toAPI(Component.text("fell")), new GlobalChannel(discordSRV)
        );
        DiscordGuildMessageChannel rejected = channel(guild, message -> {
            throw failure;
        });
        Task<Void> result = new DeathMessageModule(discordSRV).sendMessageToChannels(
                new DeathMessageConfig(), event, player, SendableDiscordMessage.builder().setContent("%message%"),
                List.of(rejected, channel(guild, message -> Task.completed(sent))), List.of()
        );

        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(1, posts.size());
        DeathMessagePostEvent post = assertInstanceOf(DeathMessagePostEvent.class, posts.getFirst());
        assertSame(event, post.getPreEvent().getPreEvent());
        assertEquals(Set.of(sent), post.getDiscordMessage().getMessages());
    }

    @Test
    void missingPermissionsNeverAddNullToTheCluster() {
        ReceivedDiscordMessage sent = fake(ReceivedDiscordMessage.class, Map.of());
        chat(deniedChannel(), channel(guild, message -> Task.completed(sent))).join();

        assertEquals(1, posts.size());
        assertEquals(Set.of(sent), posts.getFirst().getDiscordMessage().getMessages());
    }

    @Test
    void noPostEventWhenEveryDestinationIsSkippedOrFails() {
        chat(deniedChannel()).join();
        assertTrue(posts.isEmpty());

        Task<ReceivedDiscordMessage> cancelled = new Task<>();
        Task<Void> result = chat(channel(guild, message -> cancelled), deniedChannel());
        cancelled.cancel(false);
        assertTrue(result.isFailed());
        assertTrue(posts.isEmpty());
    }

    @Test
    void chatHonorsCancellationAndMessageChangesPerGuild() {
        SendableDiscordMessage replacement = SendableDiscordMessage.builder().setContent("edited").build();
        ReceivedDiscordMessage sent = fake(ReceivedDiscordMessage.class, Map.of());
        List<SendableDiscordMessage> attempts = new ArrayList<>();
        events.subscribe(GameChatMessagePostProcessEvent.class, event -> {
            if (event.getChannels().getFirst().getGuild().equals(guild)) {
                event.setCancelled(true);
            } else {
                event.setMessage(replacement);
            }
        });

        chat(channel(guild, message -> fail("Cancelled send")), channel(guild(2), message -> {
            attempts.add(message);
            return Task.completed(sent);
        })).join();

        assertEquals(List.of(replacement), attempts);
        assertEquals(1, posts.size());
        assertSame(replacement, posts.getFirst().getPreEvent().getMessage());
        assertEquals(Set.of(sent), posts.getFirst().getDiscordMessage().getMessages());
    }

    private Task<Void> chat(DiscordGuildMessageChannel... channels) {
        GameChatMessagePreProcessEvent event = new GameChatMessagePreProcessEvent(
                null, player, ComponentUtil.toAPI(Component.text("hello")), new GlobalChannel(discordSRV)
        );
        return new MinecraftToDiscordChatModule(discordSRV).sendMessageToChannels(
                new MinecraftToDiscordChatConfig(), event, player, SendableDiscordMessage.builder().setContent("%message%"),
                List.of(channels), List.of()
        );
    }

    private DiscordGuild guild(long id) {
        SelfMember self = fake(SelfMember.class, Map.of("hasPermission", args -> !denied.contains(args[0])));
        Guild jda = fake(Guild.class, Map.of("getSelfMember", args -> self, "getIdLong", args -> id));
        return mock.discordAPI().getGuild(jda);
    }

    private DiscordGuildMessageChannel deniedChannel() {
        DiscordGuildMessageChannel channel = channel(guild, message -> fail("Cannot send without permissions"));
        denied.add((GuildMessageChannel) channel.getAsJDAMessageChannel());
        return channel;
    }

    private DiscordGuildMessageChannel channel(
            DiscordGuild guild, Function<SendableDiscordMessage, Task<ReceivedDiscordMessage>> send
    ) {
        GuildMessageChannel jda = fake(GuildMessageChannel.class, Map.of("getGuild", args -> guild.asJDA()));
        return fake(DiscordGuildMessageChannel.class, Map.of(
                "getGuild", args -> guild,
                "getAsJDAMessageChannel", args -> jda,
                "sendMessage", args -> send.apply((SendableDiscordMessage) args[0])
        ));
    }

    private static <T> T fake(Class<T> type, Map<String, Function<Object[], ?>> methods) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
            switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> type.getSimpleName();
                default -> {
                    Function<Object[], ?> implementation = methods.get(method.getName());
                    if (implementation == null) {
                        throw new AssertionError("Unexpected call to " + method);
                    }
                    yield implementation.apply(args);
                }
            }
        ));
    }
}
