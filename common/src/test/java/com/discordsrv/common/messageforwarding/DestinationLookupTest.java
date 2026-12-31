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

package com.discordsrv.common.messageforwarding;

import com.discordsrv.api.discord.entity.channel.DiscordGuildMessageChannel;
import com.discordsrv.api.discord.entity.channel.DiscordMessageChannel;
import com.discordsrv.api.discord.entity.channel.DiscordTextChannel;
import com.discordsrv.api.discord.entity.channel.DiscordThreadChannel;
import com.discordsrv.api.task.Task;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.MockDiscordSRV;
import com.discordsrv.common.config.main.generic.DestinationConfig;
import com.discordsrv.common.config.main.generic.ThreadConfig;
import com.discordsrv.common.core.eventbus.EventBusImpl;
import com.discordsrv.common.discord.api.DiscordAPIImpl;
import com.discordsrv.common.exception.MessageException;
import com.discordsrv.common.helper.DestinationLookupHelper;
import com.discordsrv.common.helper.DestinationLookupHelper.LookupResult;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static com.discordsrv.common.messageforwarding.MessageTestFixtures.fake;
import static org.junit.jupiter.api.Assertions.*;

class DestinationLookupTest {

    private final MockDiscordSRV mock = MockDiscordSRV.getInstance();
    private final EventBusImpl events = new EventBusImpl(mock);
    private final Map<Long, DiscordMessageChannel> channels = new HashMap<>();
    private final DiscordSRV server = fake(DiscordSRV.class, Map.of(
            "eventBus", args -> events,
            "placeholderService", args -> mock.placeholderService(),
            "caffeineBuilder", args -> Caffeine.newBuilder().executor(Runnable::run),
            "discordAPI", args -> this.api
    ));
    private final DiscordAPIImpl api = new LocalDiscordAPI();
    private final DestinationLookupHelper lookup = new DestinationLookupHelper(server);
    private final DestinationConfig config = new DestinationConfig();

    public class LocalDiscordAPI extends DiscordAPIImpl {
        LocalDiscordAPI() {
            super(server);
        }

        @Override
        public DiscordMessageChannel getMessageChannelById(long id) {
            return channels.get(id);
        }
    }

    @Test
    void repeatedIdsAndNamedThreadsResolveOnceInConfigurationOrder() {
        DiscordGuildMessageChannel first = fake(DiscordGuildMessageChannel.class, Map.of("getId", args -> 2L));
        DiscordThreadChannel direct = thread(3);
        DiscordThreadChannel named = thread(3);
        channels.put(2L, first);
        channels.put(3L, direct);
        channels.put(4L, fake(DiscordTextChannel.class, Map.of("getActiveThreads", args -> List.of(named))));
        config.channelIds.addAll(List.of(2L, 0L, 3L, 2L, 99L));
        config.threads.add(threadConfig(4));

        LookupResult result = lookup.lookupDestination(config, false, false).join();

        assertEquals(List.of(first, direct), result.channels());
        assertEquals(1, result.errors().size());
        assertInstanceOf(MessageException.class, result.errors().getFirst());
    }

    @Test
    void strictLookupStillFailsWhenOneChannelIsMissing() {
        channels.put(3L, thread(3));
        config.channelIds.addAll(List.of(3L, 99L, 3L));

        Task<LookupResult> result = lookup.lookupDestination(config, false, true);

        assertInstanceOf(MessageException.class, assertThrows(CompletionException.class, result::join).getCause());
    }

    @Test
    void outOfOrderCompletionsKeepTheFirstConfiguredCopyAndOtherSuccessfulChannels() {
        Task<DiscordThreadChannel> first = pendingThread(10);
        Task<DiscordThreadChannel> second = pendingThread(11);
        config.threads.add(threadConfig(10)); // Both entries share the same pending creation.
        Task<DiscordThreadChannel> failed = pendingThread(13);
        Task<LookupResult> result = lookup.lookupDestination(config, true, false);
        DiscordThreadChannel original = thread(20);
        DiscordThreadChannel other = thread(21);
        IllegalStateException error = new IllegalStateException("Thread unavailable");

        failed.completeExceptionally(error);
        second.complete(other);
        assertFalse(result.isDone());
        first.complete(original);

        assertEquals(List.of(original, other), result.join().channels());
        assertEquals(1, result.join().errors().size());
        assertSame(error, result.join().errors().getFirst().getCause());
    }

    private ThreadConfig threadConfig(long parentId) {
        ThreadConfig thread = new ThreadConfig("bridge");
        thread.channelId = parentId;
        return thread;
    }

    private DiscordThreadChannel thread(long id) {
        return fake(DiscordThreadChannel.class, Map.of(
                "getId", args -> id,
                "getName", args -> "bridge",
                "isPublic", args -> true,
                "isArchived", args -> false
        ));
    }

    private Task<DiscordThreadChannel> pendingThread(long parentId) {
        ThreadConfig thread = threadConfig(parentId);
        thread.unarchiveExisting = false;
        config.threads.add(thread);
        Task<DiscordThreadChannel> created = new Task<>();
        SelfMember self = fake(SelfMember.class, Map.of("hasPermission", args -> true));
        Guild guild = fake(Guild.class, Map.of("getSelfMember", args -> self));
        IThreadContainer container = fake(IThreadContainer.class, Map.of("getGuild", args -> guild));
        channels.put(parentId, fake(DiscordTextChannel.class, Map.of(
                "getActiveThreads", args -> List.of(),
                "getAsJDAThreadContainer", args -> container,
                "createThread", args -> created
        )));
        return created;
    }
}
