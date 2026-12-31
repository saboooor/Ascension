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
import com.discordsrv.api.discord.entity.channel.DiscordMessageChannel;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage;
import com.discordsrv.api.eventbus.EventBus;
import com.discordsrv.api.eventbus.EventPriorities;
import com.discordsrv.api.events.discord.message.DiscordMessageReceiveEvent;
import com.discordsrv.api.events.message.post.discord.DiscordChatMessagePostEvent;
import com.discordsrv.api.events.message.postprocess.discord.DiscordChatMessagePostProcessEvent;
import com.discordsrv.api.events.message.preprocess.discord.DiscordChatMessagePreProcessEvent;
import com.discordsrv.api.player.DiscordSRVPlayer;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.MockDiscordSRV;
import com.discordsrv.common.config.main.channels.base.BaseChannelConfig;
import com.discordsrv.common.config.main.channels.base.ChannelConfig;
import com.discordsrv.common.core.eventbus.EventBusImpl;
import com.discordsrv.common.feature.console.Console;
import com.discordsrv.common.feature.messageforwarding.discord.DiscordToMinecraftChatModule;
import com.discordsrv.common.helper.ChannelConfigHelper;
import com.discordsrv.common.helper.TestHelper;
import com.discordsrv.common.util.ComponentUtil;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.discordsrv.common.messageforwarding.MessageTestFixtures.fake;
import static org.junit.jupiter.api.Assertions.*;

class DiscordChatDeliveryTest {

    private final MockDiscordSRV mock = MockDiscordSRV.getInstance();
    private final EventBus events = new EventBusImpl(mock);
    private final Map<GameChannel, BaseChannelConfig> channels = new LinkedHashMap<>();
    private final List<String> delivered = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private final List<DiscordChatMessagePostEvent> posts = new ArrayList<>();
    private final Console console = fake(Console.class, Map.of(
            "sendMessage", args -> logged.add(PlainTextComponentSerializer.plainText().serialize((Component) args[0]))
    ));
    private final DiscordSRV server = fake(DiscordSRV.class, Map.of(
            "isReady", args -> true,
            "logger", args -> mock.logger(),
            "eventBus", args -> events,
            "console", args -> console,
            "componentFactory", args -> mock.componentFactory(),
            "caffeineBuilder", args -> Caffeine.newBuilder().executor(Runnable::run),
            "channelConfig", args -> this.configs
    ));
    private final ChannelConfigHelper configs = new TestChannels();
    private final DiscordToMinecraftChatModule module = new DiscordToMinecraftChatModule(server);
    private final DiscordMessageChannel source = fake(DiscordMessageChannel.class, Map.of("getId", args -> 10L));
    private final DiscordUser author = fake(DiscordUser.class, Map.of("getId", args -> 20L, "isBot", args -> false));

    // The event bus needs public access to the helper's inherited listener methods.
    public class TestChannels extends ChannelConfigHelper {
        TestChannels() {
            super(server);
        }

        @Override
        public Map<GameChannel, BaseChannelConfig> resolve(DiscordMessageChannel channel) {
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

    private ChannelConfig channel(String name) {
        return channel(name, null);
    }

    private ChannelConfig channel(String name, List<DiscordSRVPlayer> recipients) {
        GameChannel channel = fake(GameChannel.class, Map.of(
                "getOwnerName", args -> "test",
                "getChannelName", args -> name,
                "getRecipients", args -> recipients,
                "sendMessage", args -> delivered.add(((MinecraftComponent) args[0]).asPlainString()),
                "sendMessageToPlayer", args -> delivered.add(((MinecraftComponent) args[1]).asPlainString())
        ));
        ChannelConfig config = new ChannelConfig();
        config.discordToMinecraft.format = name + ": %message%";
        config.discordToMinecraft.consoleFormat = "%message% | %formatted_message%";
        channels.put(channel, config);
        return config;
    }

    private void receive(String content) {
        events.publish(new DiscordMessageReceiveEvent(null, source, message(content)));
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
                Map.entry("getMentionedUsers", args -> Set.of()),
                Map.entry("getMentionedMembers", args -> Set.of()),
                Map.entry("isWebhookMessage", args -> false),
                Map.entry("isFromSelf", args -> false)
        ));
    }
}
