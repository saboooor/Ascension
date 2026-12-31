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
import com.discordsrv.api.discord.connection.details.DiscordGatewayIntent;
import com.discordsrv.api.discord.entity.DiscordUser;
import com.discordsrv.api.discord.entity.channel.DiscordGuildMessageChannel;
import com.discordsrv.api.discord.entity.channel.DiscordMessageChannel;
import com.discordsrv.api.discord.entity.channel.DiscordThreadChannel;
import com.discordsrv.api.discord.entity.guild.DiscordGuildMember;
import com.discordsrv.api.discord.entity.message.DiscordMessageEmbed;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage.Attachment;
import com.discordsrv.api.discord.entity.message.SendableDiscordMessage;
import com.discordsrv.api.eventbus.EventPriorities;
import com.discordsrv.api.eventbus.Subscribe;
import com.discordsrv.api.events.discord.message.DiscordMessageDeleteEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageUpdateEvent;
import com.discordsrv.api.events.message.post.game.AbstractGameMessagePostEvent;
import com.discordsrv.api.events.message.preprocess.discord.DiscordChatMessagePreProcessEvent;
import com.discordsrv.api.placeholder.format.PlainPlaceholderFormat;
import com.discordsrv.api.placeholder.provider.SinglePlaceholder;
import com.discordsrv.api.task.Task;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.config.main.channels.MirroringConfig;
import com.discordsrv.common.config.main.channels.base.BaseChannelConfig;
import com.discordsrv.common.config.main.channels.base.IChannelConfig;
import com.discordsrv.common.config.main.generic.DiscordUserFilterConfig;
import com.discordsrv.common.core.logging.NamedLogger;
import com.discordsrv.common.core.module.type.AbstractModule;
import com.discordsrv.common.util.DiscordPermissionUtil;
import com.github.benmanes.caffeine.cache.Cache;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

public class DiscordMessageMirroringModule extends AbstractModule<DiscordSRV> {

    private final Cache<Long, Cache<Long, Sync>> mapping;

    public DiscordMessageMirroringModule(DiscordSRV discordSRV) {
        super(discordSRV, new NamedLogger(discordSRV, "DISCORD_MIRRORING"));
        this.mapping = discordSRV.caffeineBuilder()
                .expireAfterWrite(60, TimeUnit.MINUTES)
                .expireAfterAccess(30, TimeUnit.MINUTES)
                .build();
    }

    @Override
    public boolean isEnabled() {
        for (BaseChannelConfig config : discordSRV.channelConfig().getAllChannels()) {
            if (config.mirroring.enabled) {
                return true;
            }
        }
        return false;
    }

    @Override
    public @NotNull Collection<DiscordGatewayIntent> requiredIntents() {
        return EnumSet.of(DiscordGatewayIntent.GUILD_MESSAGES, DiscordGatewayIntent.MESSAGE_CONTENT);
    }

    @SuppressWarnings("unchecked")
    @Subscribe(priority = EventPriorities.LAST, ignoreCancelled = false)
    public <CC extends BaseChannelConfig & IChannelConfig> void onDiscordChatMessageProcessing(DiscordChatMessagePreProcessEvent event) {
        if (checkCancellation(event)) {
            return;
        }
        if (event instanceof DiscordToMinecraftChatModule.ChannelEvent channelEvent && !channelEvent.startMirroring()) {
            return;
        }

        Map<GameChannel, BaseChannelConfig> channels = discordSRV.channelConfig().resolve(event.getChannel());
        if (channels.isEmpty()) {
            return;
        }

        ReceivedDiscordMessage message = event.getMessage();

        Sync pending = null;
        List<Task<MirrorOperation>> futures = new ArrayList<>();
        // Share downloads across channels, but apply each channel's upload and link settings independently.
        Map<Attachment, byte[]> downloads = new HashMap<>();

        for (Map.Entry<GameChannel, BaseChannelConfig> entry : channels.entrySet()) {
            BaseChannelConfig baseChannelConfig = entry.getValue();
            MirroringConfig config = baseChannelConfig.mirroring;
            if (!config.enabled) {
                continue;
            }

            DiscordUserFilterConfig ignores = config.ignores;
            if (ignores != null && ignores.included(message)) {
                continue;
            }

            CC channelConfig = baseChannelConfig instanceof IChannelConfig ? (CC) baseChannelConfig : null;
            if (channelConfig == null) {
                continue;
            }

            // Register only eligible messages, before a download or lookup can race a deletion.
            if (pending == null) {
                pending = new Sync(getReference(message, config), new ArrayList<>());
                getCache(event.getChannel().getId()).put(message.getId(), pending);
            } else if (pending.deleted) {
                break;
            }

            MirrorAttachments attachments = new MirrorAttachments(
                    message.getAttachments(), config.attachments, downloads, this::downloadAttachment
            );

            if (pending.deleted) {
                break;
            }
            futures.add(
                    discordSRV.destinations().lookupDestination(channelConfig.destination(), true, false)
                            .thenApply(lookupResult -> {
                                if (lookupResult.anyErrors()) {
                                    logger().warning(lookupResult.compositeError("Failed to mirror message to some channels"));
                                }

                                return new MirrorOperation(config, lookupResult.channels(), attachments);
                            })
            );
        }

        if (pending == null) {
            return;
        }
        Sync sync = pending;
        Task.allOf(futures).then(operations -> {
            Set<Long> channelIdsHandled = new HashSet<>();
            List<Task<Void>> sends = new ArrayList<>();
            for (MirrorOperation operation : operations) {
                MirroringConfig config = operation.config;
                MirrorAttachments attachments = operation.attachments;
                for (DiscordGuildMessageChannel mirrorChannel : operation.targets) {
                    if (sync.deleted) {
                        break;
                    }
                    long channelId = mirrorChannel.getId();
                    if (channelId == event.getChannel().getId() || channelIdsHandled.contains(channelId)) {
                        continue;
                    }
                    channelIdsHandled.add(channelId);

                    GuildMessageChannel channel = (GuildMessageChannel) mirrorChannel.getAsJDAMessageChannel();

                    String missingPermissions = DiscordPermissionUtil.missingPermissionsString(
                            channel,
                            Permission.VIEW_CHANNEL,
                            Permission.MANAGE_WEBHOOKS,
                            attachments.links != null ? Permission.MESSAGE_EMBED_LINKS : null,
                            !attachments.uploads.isEmpty() ? Permission.MESSAGE_ATTACH_FILES : null
                    );
                    if (missingPermissions != null) {
                        logger().error("Failed to mirror message to " + describeChannel(mirrorChannel) + ": " + missingPermissions);
                        continue;
                    }

                    SendableDiscordMessage.Builder messageBuilder = convert(message, mirrorChannel, config);
                    attachments.addTo(messageBuilder);
                    if (messageBuilder.isEmpty()) {
                        logger().debug("Nothing to mirror to " + mirrorChannel + ", skipping");
                        continue;
                    }

                    sends.add(sendMirror(sync, mirrorChannel, config, messageBuilder.build()));
                }
            }
            return Task.allOf(sends);
        }).whenComplete((ignored, error) -> {
            sync.finished = true;
            forgetIfEmpty(sync);
            if (error != null) {
                logger().error("Failed to mirror message", error);
            }
        });
    }

    private Task<Void> sendMirror(
            Sync sync,
            DiscordGuildMessageChannel channel,
            MirroringConfig config,
            SendableDiscordMessage outgoing
    ) {
        Task<ReceivedDiscordMessage> send;
        try {
            send = channel.sendMessage(outgoing);
        } catch (RuntimeException error) {
            send = Task.failed(error);
        }

        return send.<Void>thenApply(mirror -> {
            MessageReference reference = getReference(mirror, config);
            Cache<Long, Sync> source = mapping.getIfPresent(sync.original.cacheChannelId());
            if (!sync.register(reference, source, getCache(reference.cacheChannelId()))) {
                deleteMirror(channel, reference);
            }
            return null;
        }).mapException(t -> {
            logger().error("Failed to mirror message to " + describeChannel(channel), t);
            for (InputStream stream : outgoing.getAttachments().keySet()) {
                try {
                    stream.close();
                } catch (IOException ignored) {}
            }
            return null;
        });
    }

    @Nullable
    private byte[] downloadAttachment(Attachment attachment) {
        Request request = new Request.Builder()
                .url(attachment.url())
                .get()
                .addHeader("Accept", "*/*")
                .build();

        try (Response response = discordSRV.httpClient().newCall(request).execute()) {
            ResponseBody body = response.body();
            if (response.isSuccessful() && body != null) {
                return body.bytes();
            }
            logger().error("Failed to download attachment for mirroring: HTTP " + response.code());
        } catch (IOException e) {
            logger().error("Failed to download attachment for mirroring", e);
        }
        return null;
    }

    static final class MirrorAttachments {

        private final Map<Attachment, byte[]> uploads = new LinkedHashMap<>();
        @Nullable
        private final DiscordMessageEmbed links;

        MirrorAttachments(
                List<Attachment> attachments,
                MirroringConfig.AttachmentConfig config,
                Map<Attachment, byte[]> downloads,
                Function<Attachment, byte[]> download
        ) {
            long maxSize = config.maximumSizeKb * 1000L;
            DiscordMessageEmbed.Builder embed = DiscordMessageEmbed.builder().setDescription("Attachments");
            for (Attachment attachment : attachments) {
                if (maxSize == 0 || (maxSize > 0 && attachment.sizeBytes() <= maxSize)) {
                    // Remember failed downloads too, so a second mirror won't retry the same file.
                    if (!downloads.containsKey(attachment)) {
                        downloads.put(attachment, download.apply(attachment));
                    }
                    byte[] bytes = downloads.get(attachment);
                    if (bytes != null) {
                        uploads.put(attachment, bytes);
                        continue;
                    }
                }

                if (config.embedAttachments) {
                    embed.addField(attachment.fileName(), "[link](" + attachment.url() + ")", true);
                }
            }
            links = embed.getFields().isEmpty() ? null : embed.build();
        }

        void addTo(SendableDiscordMessage.Builder message) {
            if (links != null) {
                message.addEmbed(links);
            }
            uploads.forEach((attachment, bytes) ->
                    message.addAttachment(new ByteArrayInputStream(bytes), attachment.fileName()));
        }
    }

    private String describeChannel(DiscordGuildMessageChannel channel) {
        return channel.toString();
    }

    @Subscribe
    public void onDiscordMessageUpdate(DiscordMessageUpdateEvent event) {
        Cache<Long, Sync> syncs = mapping.getIfPresent(event.getChannel().getId());
        if (syncs == null) {
            return;
        }

        ReceivedDiscordMessage message = event.getMessage();
        Sync sync = syncs.getIfPresent(message.getId());
        if (sync == null || sync.original == null || !sync.original.isMatching(message)) {
            return;
        }

        for (MessageReference reference : sync.snapshot()) {
            DiscordGuildMessageChannel channel = reference.getMessageChannel(discordSRV);
            if (channel == null) {
                continue;
            }

            SendableDiscordMessage sendableMessage = convert(message, channel, reference.config).build();
            channel.editMessageById(reference.messageId, sendableMessage)
                    .whenFailed(t -> logger().error("Failed to update mirrored message in " + channel));
        }
    }

    @Subscribe
    public void onDiscordMessageDelete(DiscordMessageDeleteEvent event) {
        Cache<Long, Sync> syncs = mapping.getIfPresent(event.getChannel().getId());
        if (syncs == null) {
            return;
        }

        Sync sync = syncs.getIfPresent(event.getMessageId());
        if (sync == null || sync.original == null) {
            return;
        }
        if (!sync.original.isMatching(event.getChannel()) || sync.original.messageId != event.getMessageId()) {
            if (sync.removeCopy(event.getChannel(), event.getMessageId())) {
                syncs.asMap().remove(event.getMessageId(), sync);
                forgetIfEmpty(sync);
            }
            return;
        }

        List<MessageReference> mirrors = sync.delete();
        forget(sync.original, sync);
        for (MessageReference reference : mirrors) {
            forget(reference, sync);
            DiscordGuildMessageChannel channel = reference.getMessageChannel(discordSRV);
            if (channel != null) {
                deleteMirror(channel, reference);
            }
        }
    }

    private void forgetIfEmpty(Sync sync) {
        if (sync.finished && sync.isEmpty()) {
            forget(sync.original, sync);
        }
    }

    private void forget(MessageReference reference, Sync sync) {
        Cache<Long, Sync> channel = mapping.getIfPresent(reference.cacheChannelId());
        if (channel != null) {
            channel.asMap().remove(reference.messageId, sync);
        }
    }

    private void deleteMirror(DiscordGuildMessageChannel channel, MessageReference reference) {
        channel.deleteMessageById(reference.messageId, reference.webhookMessage)
                .whenFailed(t -> logger().error("Failed to delete mirrored message in " + describeChannel(channel)));
    }

    @Subscribe
    public void onGameMessageForwarded(AbstractGameMessagePostEvent<?> event) {
        Set<? extends ReceivedDiscordMessage> messages = event.getDiscordMessage().getMessages();

        Map<ReceivedDiscordMessage, MessageReference> references = new LinkedHashMap<>();
        for (ReceivedDiscordMessage message : messages) {
            DiscordMessageChannel channel = message.getChannel();

            BaseChannelConfig channelConfig = discordSRV.channelConfig()
                    .resolve(channel)
                    .values()
                    .stream()
                    .filter(config -> config instanceof IChannelConfig && ((IChannelConfig) config).destination().contains(channel))
                    .findAny()
                    .orElse(null);
            if (channelConfig == null) {
                continue;
            }

            MessageReference reference = getReference(message, channelConfig.mirroring);
            references.put(message, reference);
        }

        putIntoCache(null, references);
    }

    @SuppressWarnings("DataFlowIssue") // Supplier always returns a non-null value
    @NotNull
    private Cache<Long, Sync> getCache(long channelId) {
        return mapping.get(
                channelId,
                k -> discordSRV.caffeineBuilder()
                        .expireAfterWrite(30, TimeUnit.MINUTES)
                        .expireAfterAccess(10, TimeUnit.MINUTES)
                        .build()
        );
    }

    private void putIntoCache(@Nullable MessageReference original, Map<ReceivedDiscordMessage, MessageReference> references) {
        if (original == null && references.size() <= 1) {
            return;
        }

        for (Map.Entry<ReceivedDiscordMessage, MessageReference> entry : references.entrySet()) {
            ReceivedDiscordMessage message = entry.getKey();
            MessageReference reference = entry.getValue();

            List<MessageReference> refs = new ArrayList<>();
            for (MessageReference ref : references.values()) {
                if (ref == reference) {
                    continue;
                }
                refs.add(ref);
            }

            getCache(message.getChannel().getId()).put(message.getId(), new Sync(original, refs));
        }
    }

    /**
     * Converts a given received message to a sendable message.
     */
    private SendableDiscordMessage.Builder convert(
            ReceivedDiscordMessage message,
            DiscordGuildMessageChannel destinationChannel,
            MirroringConfig config
    ) {
        DiscordGuildMember member = message.getMember();
        DiscordUser user = message.getAuthor();
        String username = discordSRV.placeholderService().replacePlaceholders(config.usernameFormat, member, user, message);
        if (username.length() > 32) {
            username = username.substring(0, 32);
        }

        ReceivedDiscordMessage replyMessage = message.getReplyingTo();
        String content = Objects.requireNonNull(message.getContent());

        String finalContent;
        if (replyMessage != null) {
            MessageReference matchingReference = null;

            Cache<Long, Sync> syncs = mapping.getIfPresent(replyMessage.getChannel().getId());
            if (syncs != null) {
                Sync sync = syncs.getIfPresent(replyMessage.getId());
                if (sync != null) {
                    matchingReference = sync.getForChannel(destinationChannel);
                }
            }

            String jumpUrl = matchingReference != null ? String.format(
                    Message.JUMP_URL,
                    Long.toUnsignedString(destinationChannel.getGuild().getId()),
                    Long.toUnsignedString(destinationChannel.getId()),
                    Long.toUnsignedString(matchingReference.messageId)
            ) : replyMessage.getJumpUrl();

            finalContent = PlainPlaceholderFormat.supplyWith(
                    PlainPlaceholderFormat.Formatting.DISCORD_MARKDOWN,
                    () -> discordSRV.placeholderService()
                            .replacePlaceholders(
                                    config.replyFormat,
                                    replyMessage,
                                    replyMessage.getMember(),
                                    replyMessage.getAuthor(),
                                    new SinglePlaceholder("message_jump_url", jumpUrl),
                                    new SinglePlaceholder("message", content)
                            )
            );
        } else {
            finalContent = content;
        }

        SendableDiscordMessage.Builder builder = SendableDiscordMessage.builder()
                .setAllowedMentions(Collections.emptyList())
                .setContent(finalContent.substring(0, Math.min(finalContent.length(), Message.MAX_CONTENT_LENGTH)))
                .setWebhookUsername(username)
                .setWebhookAvatarUrl(
                        member != null
                            ? member.getEffectiveAvatarUrl()
                            : user.getEffectiveAvatarUrl()
                );
        for (DiscordMessageEmbed embed : message.getEmbeds()) {
            builder.addEmbed(embed);
        }
        return builder;
    }

    private MessageReference getReference(ReceivedDiscordMessage message, MirroringConfig config) {
        return getReference(message.getChannel(), message.getId(), message.isWebhookMessage(), config);
    }

    private MessageReference getReference(
            DiscordMessageChannel channel,
            long messageId,
            boolean webhookMessage,
            MirroringConfig config
    ) {
        if (channel instanceof DiscordThreadChannel) {
            DiscordThreadChannel threadChannel = (DiscordThreadChannel) channel;
            return new MessageReference(threadChannel, messageId, webhookMessage, config);
        } else {
            return new MessageReference(channel, messageId, webhookMessage, config);
        }
    }

    private static class MirrorOperation {

        private final MirroringConfig config;
        private final List<DiscordGuildMessageChannel> targets;
        private final MirrorAttachments attachments;

        public MirrorOperation(
                MirroringConfig config,
                List<DiscordGuildMessageChannel> targets,
                MirrorAttachments attachments
        ) {
            this.config = config;
            this.targets = targets;
            this.attachments = attachments;
        }
    }

    static final class Sync {

        private final MessageReference original;
        private final List<MessageReference> mirrors;
        private volatile boolean deleted;
        private volatile boolean finished;

        public Sync(MessageReference original, List<MessageReference> mirrors) {
            this.original = original;
            this.mirrors = mirrors;
        }

        // Publish the reverse lookup and record the copy under the same lock as deletion.
        // A late completion is deleted by its caller instead of restoring the mapping.
        synchronized boolean register(
                MessageReference mirror,
                @Nullable Cache<Long, Sync> source,
                Cache<Long, Sync> destination
        ) {
            if (deleted) {
                return false;
            }
            // Expiration alone must neither remove a delivered message nor revive a stale lookup.
            if (source != null && source.getIfPresent(original.messageId) == this) {
                mirrors.add(mirror);
                destination.put(mirror.messageId, this);
            }
            return true;
        }

        synchronized boolean removeCopy(DiscordMessageChannel channel, long messageId) {
            return mirrors.removeIf(mirror -> mirror.messageId == messageId && mirror.isMatching(channel));
        }

        synchronized boolean isEmpty() {
            return mirrors.isEmpty();
        }

        synchronized List<MessageReference> snapshot() {
            return List.copyOf(mirrors);
        }

        synchronized List<MessageReference> delete() {
            deleted = true;
            List<MessageReference> copies = snapshot();
            mirrors.clear();
            return copies;
        }

        public synchronized MessageReference getForChannel(DiscordGuildMessageChannel channel) {
            if (deleted) {
                return null;
            }
            if (original != null && original.isMatching(channel)) {
                return original;
            }
            for (MessageReference mirror : mirrors) {
                if (mirror.isMatching(channel)) {
                    return mirror;
                }
            }
            return null;
        }

    }

    static final class MessageReference {

        private final long channelId;
        private final long threadId;
        private final long messageId;
        private final boolean webhookMessage;
        private final MirroringConfig config;

        public MessageReference(
                DiscordMessageChannel messageChannel,
                long messageId,
                boolean webhookMessage,
                MirroringConfig config
        ) {
            this(messageChannel.getId(), -1L, messageId, webhookMessage, config);
        }

        public MessageReference(
                DiscordThreadChannel threadChannel,
                long messageId,
                boolean webhookMessage,
                MirroringConfig config
        ) {
            this(threadChannel.getParentChannel().getId(), threadChannel.getId(), messageId, webhookMessage, config);
        }

        public MessageReference(
                long channelId,
                long threadId,
                long messageId,
                boolean webhookMessage,
                MirroringConfig config
        ) {
            this.channelId = channelId;
            this.threadId = threadId;
            this.messageId = messageId;
            this.webhookMessage = webhookMessage;
            this.config = config;
        }

        long cacheChannelId() {
            return threadId == -1 ? channelId : threadId;
        }

        @Nullable
        public DiscordGuildMessageChannel getMessageChannel(DiscordSRV discordSRV) {
            DiscordMessageChannel channel = discordSRV.discordAPI().getMessageChannelById(cacheChannelId());
            return channel instanceof DiscordGuildMessageChannel guildChannel && isMatching(guildChannel)
                    ? guildChannel
                    : null;
        }

        public boolean isMatching(DiscordMessageChannel channel) {
            return channel instanceof DiscordThreadChannel
                    ? channel.getId() == threadId
                            && ((DiscordThreadChannel) channel).getParentChannel().getId() == channelId
                    : threadId == -1 && channel.getId() == channelId;
        }

        public boolean isMatching(ReceivedDiscordMessage message) {
            return isMatching(message.getChannel()) && messageId == message.getId();
        }
    }
}
