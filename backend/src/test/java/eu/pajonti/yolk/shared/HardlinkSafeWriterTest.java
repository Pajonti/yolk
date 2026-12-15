package eu.pajonti.yolk.shared;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HardlinkSafeWriterTest {

    @TempDir
    Path tempDir;

    @Test
    void safeCopyOnWriteBreaksHardlinkWithoutMutatingTorrentSeedFile() throws Exception {
        Path downloadsFile = tempDir.resolve("downloads-book.epub");
        Path libraryFile = tempDir.resolve("library-book.epub");
        Files.writeString(downloadsFile, "ORIGINAL-SEED-BYTES", StandardCharsets.UTF_8);
        Files.createLink(libraryFile, downloadsFile);

        assertThat(HardlinkSafeWriter.linkCount(downloadsFile)).isEqualTo(2);
        Long originalInode = HardlinkSafeWriter.readInode(downloadsFile);

        HardlinkSafeWriter.WriteResult result = HardlinkSafeWriter.writeSafely(
                libraryFile,
                HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE,
                tmp -> Files.writeString(tmp, "UPDATED-METADATA-BYTES", StandardCharsets.UTF_8)
        );

        assertThat(result.brokeHardlink()).isTrue();
        assertThat(Files.readString(libraryFile)).isEqualTo("UPDATED-METADATA-BYTES");
        assertThat(Files.readString(downloadsFile)).isEqualTo("ORIGINAL-SEED-BYTES");
        assertThat(HardlinkSafeWriter.linkCount(downloadsFile)).isEqualTo(1);
        assertThat(HardlinkSafeWriter.readInode(downloadsFile)).isEqualTo(originalInode);
        assertThat(result.inode()).isNotEqualTo(originalInode);
    }

    @Test
    void readOnlyPolicyRefusesAnyMutation() throws Exception {
        Path file = tempDir.resolve("locked.epub");
        Files.writeString(file, "KEEP", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> HardlinkSafeWriter.writeSafely(
                file,
                HardlinkSafeWriter.StoragePolicy.READ_ONLY,
                tmp -> Files.writeString(tmp, "MUTATED", StandardCharsets.UTF_8)
        )).isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(file)).isEqualTo("KEEP");
    }

    @Test
    void inPlacePolicyPreservesInodeWhenExplicitlyConfigured() throws Exception {
        Path file = tempDir.resolve("inplace.epub");
        Files.writeString(file, "V1", StandardCharsets.UTF_8);
        Long inodeBefore = HardlinkSafeWriter.readInode(file);

        HardlinkSafeWriter.WriteResult res = HardlinkSafeWriter.writeSafely(
                file,
                HardlinkSafeWriter.StoragePolicy.IN_PLACE,
                tmp -> Files.writeString(tmp, "V2-LONGER", StandardCharsets.UTF_8)
        );

        assertThat(res.brokeHardlink()).isFalse();
        assertThat(res.inode()).isEqualTo(inodeBefore);
        assertThat(Files.readString(file)).isEqualTo("V2-LONGER");
    }
}
