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

import com.discordsrv.api.discord.entity.message.DiscordMessageEmbed;
import com.discordsrv.api.discord.entity.message.ReceivedDiscordMessage.Attachment;
import com.discordsrv.api.discord.entity.message.SendableDiscordMessage;
import com.discordsrv.common.config.main.channels.MirroringConfig;
import com.discordsrv.common.feature.messageforwarding.discord.DiscordMessageMirroringModule.MirrorAttachments;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class MirrorAttachmentsTest {

    private static final Attachment SMALL = new Attachment("small.txt", "https://example.invalid/small", null, 1000);
    private static final Attachment LARGE = new Attachment("large.txt", "https://example.invalid/large", null, 1001);

    private final Map<Attachment, byte[]> downloads = new HashMap<>();
    private final List<Attachment> requested = new ArrayList<>();

    private MirrorAttachments prepare(int maximumSizeKb, boolean embedAttachments) {
        MirroringConfig.AttachmentConfig config = new MirroringConfig.AttachmentConfig();
        config.maximumSizeKb = maximumSizeKb;
        config.embedAttachments = embedAttachments;
        return new MirrorAttachments(List.of(SMALL, LARGE), config, downloads, attachment -> {
            requested.add(attachment);
            return new byte[attachment.sizeBytes()];
        });
    }

    private SendableDiscordMessage build(MirrorAttachments attachments) {
        SendableDiscordMessage.Builder builder = SendableDiscordMessage.builder();
        attachments.addTo(builder);
        return builder.build();
    }

    private List<String> links(SendableDiscordMessage message) {
        return message.getEmbeds().stream()
                .flatMap(embed -> embed.getFields().stream())
                .map(DiscordMessageEmbed.Field::getValue)
                .toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void eachMirrorUsesItsOwnLimits(boolean linksFirst) {
        MirrorAttachments first = linksFirst ? prepare(-1, true) : prepare(0, true);
        MirrorAttachments limited = prepare(1, true);
        MirrorAttachments last = linksFirst ? prepare(0, true) : prepare(-1, true);

        SendableDiscordMessage linksOnly = build(linksFirst ? first : last);
        assertTrue(linksOnly.getAttachments().isEmpty());
        assertEquals(List.of("[link](" + SMALL.url() + ")", "[link](" + LARGE.url() + ")"), links(linksOnly));

        SendableDiscordMessage mixed = build(limited);
        assertEquals(List.of(SMALL.fileName()), List.copyOf(mixed.getAttachments().values()));
        assertEquals(List.of("[link](" + LARGE.url() + ")"), links(mixed));

        SendableDiscordMessage uploadsOnly = build(linksFirst ? last : first);
        assertEquals(List.of(SMALL.fileName(), LARGE.fileName()), List.copyOf(uploadsOnly.getAttachments().values()));
        assertTrue(uploadsOnly.getEmbeds().isEmpty());
        assertEquals(List.of(SMALL, LARGE), requested);
    }

    @Test
    public void eachDestinationGetsAFreshStream() throws IOException {
        MirrorAttachments attachments = prepare(1, false);
        for (int i = 0; i < 2; i++) {
            SendableDiscordMessage message = build(attachments);
            assertTrue(message.getEmbeds().isEmpty());
            assertEquals(1, message.getAttachments().size());
            assertEquals(SMALL.sizeBytes(), message.getAttachments().keySet().iterator().next().readAllBytes().length);
        }
        assertEquals(List.of(SMALL), requested);
    }

    @Test
    public void disabledUploadsIgnoreCachedFiles() {
        assertTrue(build(prepare(-1, false)).isEmpty());
        assertEquals(2, links(build(prepare(-1, true))).size());
        assertTrue(requested.isEmpty());
        assertEquals(2, build(prepare(Integer.MAX_VALUE, false)).getAttachments().size());
        assertTrue(build(prepare(-1, false)).isEmpty());
    }

    @Test
    public void failedDownloadOnlyProducesLinksWhenEnabled() {
        MirroringConfig.AttachmentConfig config = new MirroringConfig.AttachmentConfig();
        config.maximumSizeKb = 0;
        MirrorAttachments failed = new MirrorAttachments(List.of(SMALL), config, downloads, attachment -> null);
        assertEquals(List.of("[link](" + SMALL.url() + ")"), links(build(failed)));
        config.embedAttachments = false;
        MirrorAttachments disabled = new MirrorAttachments(List.of(SMALL), config, downloads, attachment -> fail("Retried download"));
        assertTrue(build(disabled).isEmpty());
    }
}
