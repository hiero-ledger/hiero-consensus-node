// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.container.utils;

import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.consensus.main.model.NodeId;

/**
 * Constants and utility methods used by the container setup code and the container code itself.
 */
public class ContainerConstants {

    /**
     * Working directory of the container
     */
    public static final String CONTAINER_APP_WORKING_DIR = "/opt/DockerApp/";

    /**
     * Path to {@code swirdls.log} file
     */
    public static final String SWIRLDS_LOG_PATH = "output/swirlds.log";

    /**
     * Path to {@code swirlds-hashstream.log} file
     */
    public static final String HASHSTREAM_LOG_PATH = "output/swirlds-hashstream/swirlds-hashstream.log";

    /**
     * Path to {@code otter.log} file (control process logs)
     */
    public static final String OTTER_LOG_PATH = "output/otter.log";

    /**
     * Path to {@code gc.log} file (GC logging output of the consensus node process)
     */
    public static final String GC_LOG_PATH = "output/gc.log";

    /**
     * Path to {@code MainNetStats{nodeId}.csv} file
     */
    public static final String METRICS_PATH = "data/stats/MainNetStats%d.csv";

    public static final String METRICS_OTHER = "data/stats/metrics.txt";

    /**
     * Path to the event stream directory
     */
    public static final String EVENT_STREAM_DIRECTORY = "hgcapp";

    /**
     * Path to the profile output directory
     */
    public static final String PROFILE_OUTPUT_DIRECTORY = "profiles/";

    /**
     * The port to open to allow connections to the
     * {@link org.hiero.otter.fixtures.container.proto.ContainerControlServiceInterface}
     */
    public static final int CONTAINER_CONTROL_PORT = 8080;

    /**
     * The port to open to allow connections to the
     * {@link org.hiero.otter.fixtures.container.proto.NodeCommunicationServiceInterface}
     */
    public static final int NODE_COMMUNICATION_PORT = 8081;

    /**
     * The base debug port used to debug the
     * {@link org.hiero.otter.fixtures.container.proto.ContainerControlServiceInterface}. The specific debug port for each
     * node is this value plus the node id.
     */
    private static final int CONTAINER_CONTROL_BASE_DEBUG_PORT = 5005;

    /**
     * The base debug port used to debug the
     * {@link org.hiero.otter.fixtures.container.proto.NodeCommunicationServiceInterface}. The specific debug port for each
     * node is this value plus the node id.
     */
    private static final int NODE_COMMUNICATION_BASE_DEBUG_PORT = 6005;

    /**
     * Returns the debug port for the {@link org.hiero.otter.fixtures.container.proto.ContainerControlServiceInterface} based
     * on the node id.
     *
     * @param nodeId the id of the node to get the debug port for
     * @return the debug port
     */
    public static int getContainerControlDebugPort(@NonNull final NodeId nodeId) {
        return CONTAINER_CONTROL_BASE_DEBUG_PORT + (int) nodeId.id();
    }

    /**
     * Returns the debug port for the {@link org.hiero.otter.fixtures.container.proto.NodeCommunicationServiceInterface}
     * based on the node id.
     *
     * @param nodeId the id of the node to get the debug port for
     * @return the debug port
     */
    public static int getNodeCommunicationDebugPort(@NonNull final NodeId nodeId) {
        return NODE_COMMUNICATION_BASE_DEBUG_PORT + (int) nodeId.id();
    }

    /**
     * Returns the JVM argument that starts a JDWP agent, so that a debugger can attach to the process. The agent
     * listens on all interfaces of the container; the port is published to the test machine only.
     *
     * @param debugPort the port the agent listens on
     * @return the JVM argument
     */
    @NonNull
    public static String getJdwpAgentArgument(final int debugPort) {
        return "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:" + debugPort;
    }
}
