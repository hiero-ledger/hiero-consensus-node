// SPDX-License-Identifier: Apache-2.0
package org.hiero.sloth.fixtures.container.utils;

import static java.util.Objects.requireNonNull;
import static org.hiero.sloth.fixtures.container.utils.ContainerConstants.CONTAINER_APP_WORKING_DIR;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallbackTemplate;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.model.Frame;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.hiero.consensus.PathsConfig;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.sloth.fixtures.util.BenchmarkSavedStateUtils;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.MountableFile;

public class ContainerUtils {
    private ContainerUtils() {
        // Utility class
    }

    /**
     * Copies a saved state directory to a container's data/saved directory.
     * This method creates a temporary directory, copies the saved state for the specified node,
     * transfers it to the container, and ensures proper ownership permissions are set.
     *
     * @param container the container to copy the saved state to
     * @param selfId the node ID of the container
     * @param pathsConfig pathsConfig
     * @param savedStateDirectory the path to the saved state directory on the host filesystem
     * @throws UncheckedIOException if an I/O error occurs while copying the saved state
     */
    public static void copySavedStateToContainer(
            @NonNull final GenericContainer<?> container,
            @NonNull final NodeId selfId,
            @NonNull final PathsConfig pathsConfig,
            @NonNull final Path savedStateDirectory) {
        requireNonNull(container, "container must not be null");
        requireNonNull(selfId, "selfId must not be null");
        requireNonNull(pathsConfig, "pathsConfig must not be null");
        requireNonNull(savedStateDirectory, "savedStateDirectory must not be null");
        try {
            final Path tempDir = Files.createTempDirectory("state-");
            BenchmarkSavedStateUtils.copySaveState(selfId, savedStateDirectory, tempDir);

            final Path dockerPath = Path.of(CONTAINER_APP_WORKING_DIR).resolve(pathsConfig.savedStateDir());

            container.copyFileToContainer(
                    MountableFile.forHostPath(tempDir.resolve(pathsConfig.savedStateDir())), dockerPath.toString());
            final DockerClient client = DockerClientFactory.instance().client();
            final ExecCreateCmdResponse exec = client.execCreateCmd(container.getContainerId())
                    .withUser("root")
                    .withCmd("sh", "-lc", "chown -R appuser:appuser " + CONTAINER_APP_WORKING_DIR + "/data")
                    .exec();

            try (final ResultCallbackTemplate<?, Frame> stream =
                    client.execStartCmd(exec.getId()).start()) {
                stream.awaitCompletion();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while changing ownership of the saved state directory", e);
            }
        } catch (final IOException exception) {
            throw new UncheckedIOException("Unable to copy saved state directory", exception);
        }
    }
}
