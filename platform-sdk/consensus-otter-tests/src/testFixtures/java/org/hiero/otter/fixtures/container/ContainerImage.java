// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.container;

import static org.hiero.otter.fixtures.container.utils.ContainerConstants.CONTAINER_APP_WORKING_DIR;
import static org.hiero.otter.fixtures.container.utils.ContainerConstants.CONTAINER_CONTROL_PORT;
import static org.hiero.otter.fixtures.container.utils.ContainerConstants.NODE_COMMUNICATION_PORT;
import static org.hiero.otter.fixtures.container.utils.ContainerConstants.getContainerControlDebugPort;
import static org.hiero.otter.fixtures.container.utils.ContainerConstants.getJdwpAgentArgument;
import static org.hiero.otter.fixtures.container.utils.ContainerConstants.getNodeCommunicationDebugPort;
import static org.hiero.otter.fixtures.internal.AbstractNetwork.NODE_IDENTIFIER_FORMAT;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.List;
import org.hiero.consensus.main.model.NodeId;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * A small convenience wrapper around {@link GenericContainer} that applies common configuration for Otter test node
 * containers. It connects the container to the provided Docker {@link Network} and publishes its ports only to the
 * test machine.
 */
public class ContainerImage extends GenericContainer<ContainerImage> {

    /**
     * Constructs a new container instance. If {@code debugEnabled} is set, the container control process starts with a
     * JDWP agent, and the debug ports are published as {@code 5005 + selfId} for the container control process and
     * {@code 6005 + selfId} for the consensus node process.
     *
     * @param dockerImage the Docker image to run
     * @param network the Docker network to attach the container to
     * @param selfId the selfId for the node Note: Previously this class bind-mounted a local saved-state directory into
     * the container. We now copy files out of the container on demand instead of mounting a directory.
     * @param debugEnabled {@code true} if a debugger should be able to attach to the processes in the container
     */
    public ContainerImage(
            @NonNull final ImageFromDockerfile dockerImage,
            @NonNull final Network network,
            @NonNull final NodeId selfId,
            final boolean debugEnabled) {
        super(dockerImage);

        final String alias = String.format(NODE_IDENTIFIER_FORMAT, selfId.id());
        final int containerControlDebugPort = getContainerControlDebugPort(selfId);
        final int nodeCommunicationDebugPort = getNodeCommunicationDebugPort(selfId);

        final List<String> command = new ArrayList<>(List.of("java"));
        if (debugEnabled) {
            command.add(getJdwpAgentArgument(containerControlDebugPort));
        }
        command.addAll(List.of(
                "-Djdk.attach.allowAttachSelf=true",
                "-XX:+StartAttachListener",
                "-jar",
                "/opt/DockerApp/apps/DockerApp.jar"));

        // Apply the common configuration expected by tests.
        // By default, the container wait for all ports listed, but we only want it to wait for the
        // container control port (and its debug port, if enabled), because the node communication service
        // is established later by the test code with the init request.
        final int[] waitForPorts = debugEnabled
                ? new int[] {CONTAINER_CONTROL_PORT, containerControlDebugPort}
                : new int[] {CONTAINER_CONTROL_PORT};
        withNetwork(network)
                .withNetworkAliases(alias)
                .withExposedPorts(CONTAINER_CONTROL_PORT, NODE_COMMUNICATION_PORT)
                .withWorkingDirectory(CONTAINER_APP_WORKING_DIR)
                .waitingFor(Wait.forListeningPorts(waitForPorts))
                .withCommand(command.toArray(String[]::new))
                .withCreateContainerCmdModifier(PublishedPorts.onlyToTestMachine());

        if (debugEnabled) {
            addFixedExposedPort(containerControlDebugPort, containerControlDebugPort);
            addFixedExposedPort(nodeCommunicationDebugPort, nodeCommunicationDebugPort);
        }
    }
}
