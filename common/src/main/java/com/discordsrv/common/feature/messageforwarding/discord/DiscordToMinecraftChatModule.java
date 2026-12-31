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

package com.discordsrv.common.feature.messageforwarding.discord;

import com.discordsrv.api.channel.GameChannel;
import com.discordsrv.api.component.DiscordTranslator;
import com.discordsrv.api.component.MinecraftComponent;
import com.discordsrv.api.discord.connection.details.DiscordGatewayIntent;
import com.discordsrv.api.discord.entity.DiscordUser;
import com.discordsrv.api.discord.entity.channel.DiscordMessageChannel;
import com.discordsrv.api.discord.entity.guild.DiscordGuild;
import com.discordsrv.api.discord.entity.guild.DiscordGuildMember;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage;
import com.discordsrv.api.eventbus.EventPriorities;
import com.discordsrv.api.eventbus.Subscribe;
import com.discordsrv.api.events.discord.message.DiscordMessageDeleteEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageReceiveEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageUpdateEvent;
import com.discordsrv.api.events.message.post.discord.DiscordChatMessagePostEvent;
import com.discordsrv.api.events.message.postprocess.discord.DiscordChatMessagePostProcessEvent;
import com.discordsrv.api.events.message.preprocess.discord.DiscordChatMessagePreProcessEvent;
import com.discordsrv.api.placeholder.util.PlaceholderReplacer;
import com.discordsrv.api.player.DiscordSRVPlayer;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.config.main.channels.DiscordToMinecraftChatConfig;
import com.discordsrv.common.config.main.channels.base.BaseChannelConfig;
import com.discordsrv.common.config.main.generic.DiscordUserFilterConfig;
import com.discordsrv.common.core.component.renderer.DiscordSRVMinecraftRenderer;
import com.discordsrv.common.core.logging.NamedLogger;
import com.discordsrv.common.core.module.type.AbstractModule;
import com.discordsrv.common.util.ComponentUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.renderer.TranslatableComponentRenderer;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class DiscordToMinecraftChatModule extends AbstractModule<DiscordSRV> {

    // Filter for ASCII control characters which have no use being displayed, but might be misinterpreted somewhere
    // Notably this excludes, 0x09 HT (\t), 0x0A LF (\n), 0x0B VT (\v) and 0x0D CR (\r) (which may be used for text formatting)
    private static final Pattern ASCII_CONTROL_FILTER = Pattern.compile("[\\u0000-\\u0008\\u000C\\u000E-\\u001F\\u007F]");

    // A regex filter matching the unicode regular expression character category "Other Symbol"
    // https://unicode.org/reports/tr18/#General_Category_Property
    private static final Pattern EMOJI_FILTER = Pattern.compile("\\p{So}");

    // Guard all pending message state with this map's lock. Channel lookups, scheduling
    // and event publication can invoke other listeners and must run outside the lock.
    private final Map<String, PendingMessage> pending = new HashMap<>();

    public DiscordToMinecraftChatModule(DiscordSRV discordSRV) {
        super(discordSRV, new NamedLogger(discordSRV, "DISCORD_TO_MINECRAFT"));
    }

    public String getKey(ReceivedDiscordMessage message) {
        return getKey(message.getChannel(), message.getId());
    }

    public String getKey(DiscordMessageChannel channel, long messageId) {
        return Long.toUnsignedString(channel.getId()) + "-" + Long.toUnsignedString(messageId);
    }

    @Override
    public boolean isEnabled() {
        for (BaseChannelConfig config : discordSRV.channelConfig().getAllChannels()) {
            if (config.discordToMinecraft.enabled) {
                return true;
            }
        }
        return false;
    }

    @Override
    public @NotNull Collection<DiscordGatewayIntent> requiredIntents() {
        return EnumSet.of(DiscordGatewayIntent.GUILD_MESSAGES, DiscordGatewayIntent.MESSAGE_CONTENT);
    }

    @Subscribe
    public void onDiscordMessageReceived(DiscordMessageReceiveEvent event) {
        ReceivedDiscordMessage message = event.getMessage();
        if (!discordSRV.isReady() || message.isFromSelf()) {
            return;
        }

        // Register before lookup because a slow integration can race a Discord edit or deletion.
        PendingMessage delivery = new PendingMessage(message);
        synchronized (pending) {
            if (isCurrentlyDisabled() || pending.putIfAbsent(delivery.key, delivery) != null) {
                return;
            }
        }

        try {
            Map<GameChannel, BaseChannelConfig> channels = discordSRV.channelConfig().resolve(event.getChannel());
            List<GameChannel> immediate = new ArrayList<>();
            for (Map.Entry<GameChannel, BaseChannelConfig> entry : channels.entrySet()) {
                DiscordToMinecraftChatConfig config = entry.getValue().discordToMinecraft;
                if (!config.enabled) {
                    continue;
                }

                if (config.delayMillis <= 0) {
                    immediate.add(entry.getKey());
                } else {
                    delivery.schedule(entry.getKey(), Duration.ofMillis(config.delayMillis));
                }
            }

            // Start all moderation delays before synchronous formatting and delivery.
            immediate.forEach(delivery::publish);
        } finally {
            synchronized (pending) {
                delivery.routing = false;
                delivery.removeIfDone();
            }
        }
    }

    @Subscribe
    public void onDiscordMessageUpdate(DiscordMessageUpdateEvent event) {
        ReceivedDiscordMessage message = event.getMessage();
        String key = getKey(message);
        synchronized (pending) {
            PendingMessage delivery = pending.get(key);
            if (delivery != null) {
                delivery.message = message;
            }
        }
    }

    @Subscribe
    public void onDiscordMessageDelete(DiscordMessageDeleteEvent event) {
        String key = getKey(event.getChannel(), event.getMessageId());
        synchronized (pending) {
            PendingMessage delivery = pending.remove(key);
            if (delivery != null) {
                delivery.cancel();
            }
        }
    }

    @Override
    public void disable() {
        synchronized (pending) {
            pending.values().forEach(PendingMessage::cancel);
            pending.clear();
        }
    }

    public static Component convertToComponent(DiscordSRV discordSRV, ReceivedDiscordMessage message, BaseChannelConfig config) {
        return convertToComponent(discordSRV, message, config, message.getContent());
    }

    private static Component convertToComponent(
            DiscordSRV discordSRV, ReceivedDiscordMessage message, BaseChannelConfig config, @Nullable String content
    ) {
        if (content == null) {
            return Component.empty();
        }
        DiscordToMinecraftChatConfig discordConfig = config.discordToMinecraft;

        PlaceholderReplacer placeholderReplacer = new PlaceholderReplacer(content);
        placeholderReplacer.replaceAll(ASCII_CONTROL_FILTER, "");
        if (discordConfig.unicodeEmojiBehaviour == DiscordToMinecraftChatConfig.EmojiBehaviour.HIDE) {
            placeholderReplacer.replaceAll(EMOJI_FILTER, "");
        }
        discordConfig.contentRegexFilters.forEach(placeholderReplacer::replaceAll);

        String discordMessage = placeholderReplacer.toString();
        if (discordMessage.trim().isEmpty()) {
            return Component.empty();
        }

        DiscordUserFilterConfig formattingLimit = discordConfig.formattingLimit;
        boolean allowed = formattingLimit.included(message);

        return DiscordSRVMinecraftRenderer.getWithContext(
                message.getGuild(),
                message.getAuthor(),
                message.getMentionedUsers(),
                message.getMentionedMembers(),
                config,
                allowed,
                () -> discordSRV.componentFactory().minecraftSerializer().serialize(discordMessage)
        );
    }

    @Subscribe(priority = EventPriorities.LAST, ignoreCancelled = false, ignoreProcessed = false)
    public void onDiscordChatMessagePreProcess(DiscordChatMessagePreProcessEvent event) {
        if (checkCancellation(event) || checkProcessor(event)) {
            return;
        }

        GameChannel gameChannel = event.getGameChannel();
        ReceivedDiscordMessage discordMessage = event.getMessage();

        BaseChannelConfig channelConfig = discordSRV.channelConfig().resolve(gameChannel);
        if (channelConfig == null) {
            logger().error("Cannot lookup config in receiving message (" + GameChannel.toString(gameChannel) + ")");
            return;
        }

        DiscordToMinecraftChatConfig chatConfig = channelConfig.discordToMinecraft;
        if (!chatConfig.enabled) {
            return;
        }

        DiscordMessageChannel channel = discordMessage.getChannel();
        DiscordUser author = discordMessage.getAuthor();
        DiscordGuildMember member = discordMessage.getMember();
        DiscordGuild guild = discordMessage.getGuild();
        boolean webhookMessage = discordMessage.isWebhookMessage();

        DiscordUserFilterConfig ignores = chatConfig.ignores;
        if (ignores != null && ignores.included(webhookMessage, author, member)) {
            if (!author.isBot()) {
                logger().debug("Message from " + author + " in " + describeChannel(gameChannel) + " is being ignored");
                // TODO: response for humans
            }
            return;
        }

        String format = webhookMessage ? chatConfig.webhookFormat : chatConfig.format;
        if (StringUtils.isBlank(format)) {
            // No sending empty message #1
            logger().debug("Message from " + author + " in " + describeChannel(gameChannel) + " not being sent, format is blank");
            return;
        }

        boolean attachments = !discordMessage.getAttachments().isEmpty() && format.contains("message_attachments");
        Component messageComponent = convertToComponent(discordSRV, discordMessage, channelConfig, event.getContent());
        if (ComponentUtil.isEmpty(messageComponent) && !attachments) {
            // No sending empty message #2
            logger().debug("Message from " + author + " in " + describeChannel(gameChannel) + " filtered entirely after serialization");
            return;
        }

        MinecraftComponent message = discordSRV.componentFactory()
                .textBuilder(format)
                // Member before User
                .addContext(discordMessage, member, author, guild, channel, channelConfig, gameChannel)
                .addContext(event.getAdditionalContexts())
                .addPlaceholder("message", messageComponent)
                .build();
        if (ComponentUtil.isEmpty(message)) {
            // No sending empty message #3
            logger().debug("Message from " + author + " in " + describeChannel(gameChannel) + " filtered entirely after building message");
            return;
        }

        Collection<? extends DiscordSRVPlayer> channelRecipients = gameChannel.getRecipients();
        List<DiscordSRVPlayer> recipients = channelRecipients != null ? new ArrayList<>(channelRecipients) : null;

        if (recipients != null) {
            recipients.removeIf(player -> !canSeeChat(player));
        }

        DiscordChatMessagePostProcessEvent postProcessEvent = new DiscordChatMessagePostProcessEvent(event, gameChannel, message, recipients);
        discordSRV.eventBus().publish(postProcessEvent);
        // The event bus only tracks who cancelled an event during dispatch.
        if (postProcessEvent.isCancelled()) {
            logger().debug("Message from " + author + " in " + describeChannel(gameChannel) + " cancelled during post-processing");
            return;
        }

        Component sourceMessage = ComponentUtil.fromAPI(postProcessEvent.getMessage());
        DiscordTranslationRenderer translationRenderer = new DiscordTranslationRenderer(postProcessEvent.getTranslators());

        MinecraftComponent genericMessage = ComponentUtil.toAPI(translationRenderer.render(sourceMessage, this));
        // GameChannel sends to a separate audience from the individually addressed players.
        boolean channelSent = false;
        try {
            gameChannel.sendMessage(genericMessage);
            channelSent = true;
        } catch (RuntimeException error) {
            logger().error("Failed to deliver Discord message to " + describeChannel(gameChannel), error);
        }

        List<DiscordSRVPlayer> delivered = sendToPlayers(gameChannel, recipients, sourceMessage, translationRenderer);
        if (!channelSent && (delivered == null || delivered.isEmpty())) {
            return;
        }

        if (chatConfig.logToConsole) {
            try {
                Component consoleComponent = ComponentUtil.fromAPI(
                        discordSRV.componentFactory().textBuilder(chatConfig.consoleFormat)
                                // Member before User
                                .addContext(discordMessage, member, author, guild, channel, channelConfig, gameChannel)
                                .addPlaceholder("message", messageComponent)
                                .addPlaceholder("formatted_message", genericMessage)
                                .build()
                );
                discordSRV.console().sendMessage(consoleComponent);
            } catch (RuntimeException error) {
                logger().error("Failed to log Discord message in " + describeChannel(gameChannel), error);
            }
        }
        logger().debug("Forwarded message from " + author + " in " + describeChannel(gameChannel)
                               + " to " + (delivered != null ? delivered.size() : 0) + " players directly");

        discordSRV.eventBus().publish(new DiscordChatMessagePostEvent(postProcessEvent, genericMessage, gameChannel, delivered));
    }

    private boolean canSeeChat(DiscordSRVPlayer player) {
        try {
            return player.isChatVisible();
        } catch (RuntimeException error) {
            logger().error("Failed to check chat visibility for " + player, error);
            return false;
        }
    }

    @Nullable
    private List<DiscordSRVPlayer> sendToPlayers(
            GameChannel gameChannel, @Nullable List<DiscordSRVPlayer> recipients,
            Component sourceMessage, DiscordTranslationRenderer renderer
    ) {
        if (recipients == null) {
            return null;
        }

        List<DiscordSRVPlayer> delivered = new ArrayList<>(recipients.size());
        for (DiscordSRVPlayer player : recipients) {
            try {
                Component component = renderer.render(sourceMessage, player);
                gameChannel.sendMessageToPlayer(player, ComponentUtil.toAPI(component));
                delivered.add(player);
            } catch (RuntimeException error) {
                logger().error("Failed to deliver Discord message to " + player + " in " + describeChannel(gameChannel), error);
            }
        }
        return delivered;
    }

    public static class DiscordTranslationRenderer extends TranslatableComponentRenderer<Object> {

        private final Map<String, DiscordTranslator> translators;

        public DiscordTranslationRenderer(Map<String, DiscordTranslator> translators) {
            this.translators = translators;
        }

        @Override
        public @NotNull Component render(@NotNull Component component, @NotNull Object context) {
            if (translators.isEmpty()) {
                return component;
            }
            return super.render(component, context);
        }

        @Override
        protected @NotNull Component renderTranslatable(
                @NotNull TranslatableComponent component,
                @NotNull Object context
        ) {
            String key = component.key();
            String[] parts = key.split("\\.", 3);
            if (parts.length != 3 || !parts[0].equals("discordsrv")) {
                return super.renderTranslatable(component, context);
            }

            DiscordSRVPlayer player = context instanceof DiscordSRVPlayer recipient ? recipient : null;
            DiscordTranslator translator = translators.get(parts[1]);
            MinecraftComponent translation = translator != null ? translator.translate(ComponentUtil.toAPI(component), player) : null;
            if (translation != null) {
                TextComponent.Builder builder = Component.text();
                builder.append(ComponentUtil.fromAPI(translation));
                return super.mergeStyleAndOptionallyDeepRender(component, builder, context);
            }

            String fallback = component.fallback();
            if (fallback != null) {
                TextComponent.Builder builder = Component.text().content(fallback);
                return this.mergeStyleAndOptionallyDeepRender(component, builder, context);
            }
            return super.renderTranslatable(component, context);
        }
    }

    private String describeChannel(GameChannel gameChannel) {
        return GameChannel.toString(gameChannel);
    }

    // Game channels have separate processing events, while mirroring handles the entire
    // source once, even when the first attempt finds no targets or its cache entry expires.
    static final class ChannelEvent extends DiscordChatMessagePreProcessEvent {

        private final AtomicBoolean mirroringStarted;

        private ChannelEvent(GameChannel channel, ReceivedDiscordMessage message, AtomicBoolean mirroringStarted) {
            super(channel, message);
            this.mirroringStarted = mirroringStarted;
        }

        boolean startMirroring() {
            return mirroringStarted.compareAndSet(false, true);
        }
    }

    private final class PendingMessage {

        private final String key;
        private ReceivedDiscordMessage message;
        private final Map<GameChannel, ScheduledFuture<?>> timers = new HashMap<>();
        private final AtomicBoolean mirroringStarted = new AtomicBoolean();
        private boolean routing = true;

        private PendingMessage(ReceivedDiscordMessage message) {
            this.key = getKey(message);
            this.message = message;
        }

        private void schedule(GameChannel channel, Duration delay) {
            synchronized (pending) {
                if (pending.get(key) != this) {
                    return;
                }
                timers.put(channel, null);
            }

            ScheduledFuture<?> future;
            try {
                future = discordSRV.scheduler().runLater(() -> publish(channel), delay);
            } catch (RejectedExecutionException error) {
                synchronized (pending) {
                    timers.remove(channel);
                }
                logger().error("Failed to schedule Discord message for " + describeChannel(channel), error);
                return;
            }

            synchronized (pending) {
                // The timer may already have fired, or the source may have been deleted.
                if (pending.get(key) == this && timers.containsKey(channel)) {
                    timers.put(channel, future);
                } else {
                    future.cancel(false);
                }
            }
        }

        private void publish(GameChannel channel) {
            ReceivedDiscordMessage current;
            synchronized (pending) {
                if (pending.get(key) != this) {
                    return;
                }
                timers.remove(channel);
                removeIfDone();
                current = message;
            }
            discordSRV.eventBus().publish(new ChannelEvent(channel, current, mirroringStarted));
        }

        private void removeIfDone() {
            if (!routing && timers.isEmpty()) {
                pending.remove(key, this);
            }
        }

        private void cancel() {
            for (ScheduledFuture<?> timer : timers.values()) {
                if (timer != null) {
                    timer.cancel(false);
                }
            }
        }
    }
}
