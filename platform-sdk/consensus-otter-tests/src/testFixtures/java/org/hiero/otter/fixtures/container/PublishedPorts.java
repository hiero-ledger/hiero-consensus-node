// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.container;

import static java.util.Objects.requireNonNull;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.function.Consumer;
import org.testcontainers.DockerClientFactory;

/**
 * Restricts the ports a container publishes on the Docker host to the address through which the test reaches the
 * Docker host. Testcontainers publishes ports without a host address, so Docker listens on every network interface of
 * the host, and anyone who can reach the host can reach the containers.
 */
final class PublishedPorts {

    private static final String LOOPBACK_ADDRESS = "127.0.0.1";

    private PublishedPorts() {}

    /**
     * Returns a modifier for the create command of a container that publishes every port of the container only on the
     * address through which the test reaches the Docker host. The host port of each binding is kept, so fixed ports
     * stay fixed and random ports stay random. Pass it to {@code withCreateContainerCmdModifier}; Testcontainers
     * applies it after it has configured the port bindings.
     *
     * @return the modifier
     */
    @NonNull
    static Consumer<CreateContainerCmd> onlyToTestMachine() {
        return cmd -> bindTo(cmd, testMachineAddress());
    }

    /**
     * Returns the address through which the test reaches the Docker host. If Docker runs on the test machine, this is
     * the loopback address. If the Docker daemon runs elsewhere, for example in a container of its own, this is the
     * address of that host, because the loopback address of the daemon is not reachable from the test.
     *
     * @return the address to publish the ports on
     */
    @NonNull
    private static String testMachineAddress() {
        final String dockerHost = DockerClientFactory.instance().dockerHostIpAddress();
        try {
            final InetAddress address = InetAddress.getByName(dockerHost);
            return address.isLoopbackAddress() ? LOOPBACK_ADDRESS : address.getHostAddress();
        } catch (final UnknownHostException e) {
            throw new UncheckedIOException("Failed to resolve the Docker host " + dockerHost, e);
        }
    }

    private static void bindTo(@NonNull final CreateContainerCmd cmd, @NonNull final String hostAddress) {
        final HostConfig hostConfig = requireNonNull(cmd.getHostConfig(), "hostConfig must not be null");
        final Ports portBindings = hostConfig.getPortBindings();
        if (portBindings == null) {
            return;
        }
        final Ports restricted = new Ports();
        portBindings.getBindings().forEach((exposedPort, bindings) -> {
            if (bindings != null) {
                for (final Ports.Binding binding : bindings) {
                    restricted.bind(exposedPort, new Ports.Binding(hostAddress, binding.getHostPortSpec()));
                }
            }
        });
        hostConfig.withPortBindings(restricted);
    }
}
