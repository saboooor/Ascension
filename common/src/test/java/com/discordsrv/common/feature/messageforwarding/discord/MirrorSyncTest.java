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

import com.discordsrv.api.task.Task;
import com.discordsrv.common.config.main.channels.MirroringConfig;
import com.discordsrv.common.feature.messageforwarding.discord.DiscordMessageMirroringModule.MessageReference;
import com.discordsrv.common.feature.messageforwarding.discord.DiscordMessageMirroringModule.Sync;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MirrorSyncTest {

    private final MirroringConfig config = new MirroringConfig();
    private final MessageReference original = new MessageReference(1, -1, 100, false, config);
    private final MessageReference fast = new MessageReference(2, -1, 200, true, config);
    private final MessageReference slow = new MessageReference(3, 4, 300, true, config);
    private final Cache<Long, Sync> source = Caffeine.newBuilder().build();
    private final Cache<Long, Sync> destination = Caffeine.newBuilder().build();
    private final Sync sync = new Sync(original, new ArrayList<>());

    MirrorSyncTest() {
        source.put(100L, sync);
    }

    @Test
    void deletionBeforeDeliveryRejectsLateCopies() {
        Task<MessageReference> send = new Task<>();
        Task<Boolean> keep = send.thenApply(copy -> sync.register(copy, source, destination));

        assertTrue(sync.delete().isEmpty());
        source.invalidate(100L);
        send.complete(slow);

        assertFalse(keep.join());
        assertNull(destination.getIfPresent(300L));
        assertTrue(sync.snapshot().isEmpty());
    }

    @Test
    void deliveredCopiesCanBeDeletedWhileAnotherSendIsPending() {
        Task<MessageReference> send = new Task<>();
        Task<Boolean> keep = send.thenApply(copy -> sync.register(copy, source, destination));

        assertTrue(sync.register(fast, source, destination));
        assertSame(sync, destination.getIfPresent(200L));
        assertEquals(List.of(fast), sync.snapshot());
        assertEquals(List.of(fast), sync.delete());
        assertTrue(sync.delete().isEmpty());

        send.complete(slow);
        assertFalse(keep.join());
        assertNull(destination.getIfPresent(300L));
        assertTrue(sync.delete().isEmpty());
    }

    @Test
    void expirationDoesNotDeleteTheCopyOrRestoreAnExpiredLookup() {
        source.invalidate(100L);
        assertTrue(sync.register(slow, source, destination));
        assertNull(destination.getIfPresent(300L));
        assertTrue(sync.snapshot().isEmpty());
    }

    @Test
    void cacheKeysUseTheThreadInsteadOfItsParentChannel() {
        assertEquals(1, original.cacheChannelId());
        assertEquals(4, slow.cacheChannelId());
    }
}
