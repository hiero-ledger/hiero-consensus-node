// SPDX-License-Identifier: Apache-2.0
import java.lang.management.ManagementFactory
import org.gradlex.javamodule.packaging.tasks.FatModuleJar
import org.hiero.gradle.environment.EnvAccess

plugins {
    id("org.hiero.gradle.module.application")
    id("org.gradlex.java-module-packaging")
}

description = "Hedera Services Test Clients for End to End Tests (EET)"

// Detect available resources and scale JVM settings accordingly
class TestResourceArgumentsProvider : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> {
        val logger =
            org.slf4j.LoggerFactory.getLogger(TestResourceArgumentsProvider::class.java) as Logger
        val availableCpus = Runtime.getRuntime().availableProcessors()
        val totalMemoryGib: Double =
            try {
                val osName = System.getProperty("os.name", "").lowercase()
                if (osName.contains("linux")) {
                    // Try cgroup limit first (container-aware), fall back to /proc/meminfo
                    val cgroupV2 = File("/sys/fs/cgroup/memory.max")
                    val cgroupV1 = File("/sys/fs/cgroup/memory/memory.limit_in_bytes")
                    val cgroupBytes: Long? =
                        when {
                            cgroupV2.exists() -> cgroupV2.readText().trim().toLongOrNull()
                            cgroupV1.exists() -> cgroupV1.readText().trim().toLongOrNull()
                            else -> null
                        }
                    if (cgroupBytes != null && cgroupBytes < Long.MAX_VALUE / 2) {
                        cgroupBytes / 1024.0 / 1024.0 / 1024.0
                    } else {
                        val memLine =
                            File("/proc/meminfo").readLines().first { line ->
                                line.startsWith("MemTotal")
                            }
                        memLine.split("\\s+".toRegex())[1].toLong() / 1024.0 / 1024.0
                    }
                } else {
                    val os =
                        ManagementFactory.getOperatingSystemMXBean()
                            as com.sun.management.OperatingSystemMXBean
                    os.totalMemorySize / 1024.0 / 1024.0 / 1024.0
                }
            } catch (_: Exception) {
                16.0
            }

        // Use all available processors but cap at 8 to avoid excessive thread contention
        val testProcessorCount = availableCpus.coerceAtMost(8)
        // Parallelism is set per-task based on actual node count (see testSubprocessConcurrent
        // below)
        // Reserve ~half of total memory for the test client JVM, leave the rest for forked node
        // JVMs and OS
        val testClientHeapGib = (totalMemoryGib / 2).toInt().coerceIn(4, 8)
        val testMaxHeap = "${testClientHeapGib}g"
        // Pass remaining memory pool to ProcessUtils, which divides by actual node count at
        // runtime; HAPI_TEST_NODE_POOL_MIB overrides the computed pool for memory-hungry suites
        // whose peak usage is dominated by native (non-JVM) allocations
        val nodePoolMib =
            System.getenv("HAPI_TEST_NODE_POOL_MIB")?.trim()?.toIntOrNull()
                ?: ((totalMemoryGib - testClientHeapGib) * 1024 * 0.8).toInt().coerceAtLeast(2048)

        logger.lifecycle(
            "Test resource detection: cpus=$availableCpus, totalMem=${String.format("%.1f", totalMemoryGib)}GiB -> processorCount=$testProcessorCount, clientHeap=$testMaxHeap, nodePool=${nodePoolMib}m",
        )

        return listOf(
            // Scale heap and processor count to match available resources
            "-Xmx$testMaxHeap",
            "-XX:ActiveProcessorCount=$testProcessorCount",
            // Limit forked node JVM heap to avoid overcommitting container/runner memory
            "-Dhapi.spec.node.poolMib=$nodePoolMib",
        )
    }
}

mainModuleInfo {
    runtimeOnly("org.junit.jupiter.engine")
    runtimeOnly("org.junit.platform.launcher")
}

testModuleInfo {
    requires("org.junit.jupiter.params")
    requires("org.mockito")
}

sourceSets { create("rcdiff") }

val unitTest =
    tasks.register<Test>("unitTest") {
        description = "Runs the test-client unit tests from src/test."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform()
    }

// The default test task runs HAPI suites from src/main; keep unit tests in its verification path.
tasks.test { dependsOn(unitTest) }

tasks.check { dependsOn(unitTest) }

// Tests start the block node CITR deploys, block-node-version in .citr-env (a BLOCK_NODE_VERSION
// environment variable overrides it), minus the v that ghcr tags and Maven versions lack
val blockNodeVersion: Provider<String> =
    providers
        .environmentVariable("BLOCK_NODE_VERSION")
        .filter { it.isNotBlank() }
        .orElse(
            providers
                .fileContents(
                    layout.settingsDirectory.file(".github/workflows/support/citr/.citr-env"),
                )
                .asText
                .map { citrEnv ->
                    citrEnv
                        .lines()
                        .firstOrNull { it.startsWith("block-node-version=") }
                        ?.substringAfter("=")
                        ?: throw GradleException("block-node-version is missing from .citr-env")
                },
        )
        .map { it.trim().removePrefix("v") }
        .map { version ->
            if (!Regex("""\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?""").matches(version)) {
                throw GradleException(
                    "Block node version '$version' isn't like v0.45.1 or v0.46.0-rc2",
                )
            }
            version
        }

tasks.withType<Test>().configureEach {
    systemProperty("hapi.spec.blocknode.version", blockNodeVersion.get())
}

tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add("-Xlint:-exports") }

tasks.register<JavaExec>("runTestClient") {
    group = "build"
    description = "Run a test client via -PtestClient=<Class>"

    classpath = configurations.runtimeClasspath.get().plus(files(tasks.jar))
    mainModule = application.mainModule
    mainClass = providers.gradleProperty("testClient")
}

val miscTags =
    "!(INTEGRATION|CRYPTO|TOKEN|RESTART|UPGRADE|SMART_CONTRACT|ND_RECONNECT|LONG_RUNNING|STATE_THROTTLING|ISS|ISS_GRPC|BLOCK_NODE|GENESIS_SUBPROCESS|SIMPLE_FEES|ATOMIC_BATCH|CLPR|MULTINETWORK|WRAPS|CUTOVER|NODE_STAKING)"
val miscTagsSerial = "$miscTags&SERIAL"

val prCheckTags =
    mapOf(
        "hapiTestAdhoc" to "ADHOC",
        "hapiTestCrypto" to "CRYPTO",
        "hapiTestCryptoSerial" to "(CRYPTO&SERIAL)",
        "hapiTestToken" to "TOKEN",
        "hapiTestTokenSerial" to "(TOKEN&SERIAL)",
        "hapiTestRestart" to "(RESTART|UPGRADE)&!PRE_CUTOVER",
        "hapiTestSmartContract" to "SMART_CONTRACT",
        "hapiTestSmartContractSerial" to "(SMART_CONTRACT&SERIAL)",
        "hapiTestNDReconnect" to "ND_RECONNECT",
        "hapiTestWraps" to "WRAPS",
        "hapiTestCutover" to "CUTOVER",
        "hapiTestTimeConsuming" to "LONG_RUNNING",
        "hapiTestTimeConsumingSerial" to "(LONG_RUNNING&SERIAL)",
        "hapiTestIss" to "ISS",
        "hapiTestIssGrpc" to "ISS_GRPC",
        "hapiTestBlockNodeCommunication" to "BLOCK_NODE",
        "hapiTestMisc" to miscTags,
        "hapiTestGenesisSubProcess" to "GENESIS_SUBPROCESS",
        "hapiTestMiscSerial" to miscTagsSerial,
        "hapiTestMiscRecords" to miscTags,
        "hapiTestMiscRecordsSerial" to miscTagsSerial,
        "hapiTestSimpleFees" to "SIMPLE_FEES",
        "hapiTestSimpleFeesSerial" to "(SIMPLE_FEES&SERIAL)",
        "hapiTestAtomicBatch" to "ATOMIC_BATCH",
        "hapiTestAtomicBatchSerial" to "(ATOMIC_BATCH&SERIAL)",
        "hapiTestStateThrottling" to "(STATE_THROTTLING&SERIAL)",
        "hapiTestClpr" to "CLPR",
        "hapiTestPreCutover" to "PRE_CUTOVER|BLOCK_HASHING",
        "hapiTestClprMultinetwork" to "MULTINETWORK",
        "hapiTestNodeStaking" to "(NODE_STAKING)&!(SERIAL)",
        "hapiTestNodeStakingSerial" to "(NODE_STAKING&SERIAL)",
    )

val clprTasks = setOf("hapiTestClpr", "hapiTestClprEmbedded", "hapiTestClprMultinetwork")

val prRemoteCheckTags =
    prCheckTags
        .filterNot {
            it.key in
                listOf(
                    "hapiTestIss",
                    "hapiTestIssGrpc",
                    "hapiTestRestart",
                    "hapiTestPreCutover",
                    "hapiTestNodeStaking",
                    "hapiTestToken",
                    "hapiTestTokenSerial",
                ) || it.key in clprTasks
        }
        .mapKeys { (key, _) -> key.replace("hapiTest", "remoteTest") }
val prCheckStartPorts =
    mapOf(
        "hapiTestAdhoc" to "25000",
        "hapiTestCrypto" to "25200",
        "hapiTestToken" to "25400",
        "hapiTestRestart" to "25600",
        "hapiTestSmartContract" to "25800",
        "hapiTestNDReconnect" to "26000",
        "hapiTestTimeConsuming" to "26200",
        "hapiTestWraps" to "26300",
        "hapiTestIss" to "26400",
        "hapiTestCutover" to "26600",
        "hapiTestMisc" to "26800",
        "hapiTestBlockNodeCommunication" to "27000",
        "hapiTestMiscRecords" to "27200",
        "hapiTestAtomicBatch" to "27400",
        "hapiTestCryptoSerial" to "27600",
        "hapiTestTokenSerial" to "27800",
        "hapiTestMiscSerial" to "28000",
        "hapiTestMiscRecordsSerial" to "28200",
        "hapiTestNodeStakingSerial" to "28400",
        "hapiTestStateThrottling" to "28600",
        "hapiTestSimpleFees" to "28800",
        "hapiTestSimpleFeesSerial" to "29000",
        "hapiTestAtomicBatchSerial" to "29200",
        "hapiTestSmartContractSerial" to "29400",
        "hapiTestClpr" to "29600",
        "hapiTestPreCutover" to "29800",
        "hapiTestGenesisSubProcess" to "30000",
        "hapiTestNodeStaking" to "30200",
        "hapiTestTimeConsumingSerial" to "30400",
        "hapiTestIssGrpc" to "30600",
    )
val prCheckPropOverrides =
    mapOf(
        "hapiTestAdhoc" to
            "tss.hintsEnabled=true,tss.historyEnabled=true,block.stateproof.verification.enabled=true",
        "hapiTestToken" to
            "hedera.transaction.maximumPermissibleUnhealthySeconds=5,platform.wiring.healthLogThreshold=5s",
        "hapiTestCrypto" to
            "blockStream.blockPeriod=1s,block.stateproof.verification.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5,platform.wiring.healthLogThreshold=5s",
        "hapiTestCryptoSerial" to
            "tss.hintsEnabled=true,tss.historyEnabled=true,blockStream.blockPeriod=1s,block.stateproof.verification.enabled=true",
        "hapiTestSmartContract" to "hedera.transaction.maximumPermissibleUnhealthySeconds=5",
        // hapiTestRestart exercises repeated freeze/upgrade/restart cycles. With history enabled,
        // the genesis chain-of-trust proof must progress under that pressure, and
        // DabEnabledUpgradeTest's upgrades start timing out, so it keeps a hints-only TSS surface
        "hapiTestRestart" to
            "blockStream.writerMode=FILE,tss.hintsEnabled=true,tss.historyEnabled=false,blockStream.blockPeriod=1s,quiescence.enabled=true,block.stateproof.verification.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5,platform.wiring.healthLogThreshold=5s",
        // The pre-cutover world mainnet runs until it cuts over (BOTH with wrapped record blocks)
        // for the jumpstart and wrapped record hash tests, plus the hapiTestRestart pins they had
        "hapiTestPreCutover" to
            "blockStream.streamMode=BOTH,blockStream.enableCutover=false,blockStream.streamWrappedRecordBlocks=true,blockStream.writerMode=FILE,tss.hintsEnabled=true,tss.historyEnabled=false,blockStream.blockPeriod=1s,quiescence.enabled=true,block.stateproof.verification.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5,platform.wiring.healthLogThreshold=5s",
        "hapiTestMisc" to
            "nodes.nodeRewardsEnabled=false,quiescence.enabled=true,block.stateproof.verification.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5,platform.wiring.healthLogThreshold=5s",
        "hapiTestMiscSerial" to
            "nodes.nodeRewardsEnabled=false,quiescence.enabled=true,block.stateproof.verification.enabled=true",
        "hapiTestTimeConsuming" to
            "nodes.nodeRewardsEnabled=false,quiescence.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5",
        "hapiTestWraps" to
            "tss.hintsEnabled=true,tss.historyEnabled=true,staking.periodMins=25,blockStream.maxBlockSizeBytes=0",
        // Starts in the pre-cutover world, which TssCutoverTest leaves only by its TSS settings;
        // FILE_AND_GRPC keeps a file drain while the block node rejects the genesis WRAPS blocks
        "hapiTestCutover" to
            "blockStream.streamMode=BOTH,blockStream.writerMode=FILE_AND_GRPC,blockStream.enableCutover=false,blockStream.streamWrappedRecordBlocks=true,blockStream.buffer.isBufferPersistenceEnabled=false,tss.hintsEnabled=false,tss.historyEnabled=false,tss.forceMockSignatures=false,tss.initialCrsParties=8,staking.periodMins=25,blockStream.maxBlockSizeBytes=0",
        "hapiTestTimeConsumingSerial" to "nodes.nodeRewardsEnabled=false,quiescence.enabled=true",
        "hapiTestStateThrottling" to "nodes.nodeRewardsEnabled=false,quiescence.enabled=true",
        "hapiTestMiscRecords" to
            "blockStream.streamMode=RECORDS,nodes.nodeRewardsEnabled=false,quiescence.enabled=true,block.stateproof.verification.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5,platform.wiring.healthLogThreshold=5s",
        "hapiTestMiscRecordsSerial" to
            "blockStream.streamMode=RECORDS,nodes.nodeRewardsEnabled=false,quiescence.enabled=true,block.stateproof.verification.enabled=true",
        "hapiTestSimpleFees" to
            "fees.simpleFeesEnabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5,hooks.hooksEnabled=true",
        "hapiTestSimpleFeesSerial" to "fees.simpleFeesEnabled=true",
        // Genesis networks get no block node, so they keep a FILE writer
        "hapiTestGenesisSubProcess" to "blockStream.writerMode=FILE",
        "hapiTestNodeStaking" to "nodes.nodeRewardsEnabled=false,quiescence.enabled=true",
        "hapiTestNodeStakingSerial" to "nodes.nodeRewardsEnabled=false,quiescence.enabled=true",
        "hapiTestNDReconnect" to "block.stateproof.verification.enabled=true",
        "hapiTestAtomicBatch" to
            "nodes.nodeRewardsEnabled=false,quiescence.enabled=true,hedera.transaction.maximumPermissibleUnhealthySeconds=5",
        "hapiTestAtomicBatchSerial" to "nodes.nodeRewardsEnabled=false,quiescence.enabled=true",
        "hapiTestClpr" to "hedera.transaction.maximumPermissibleUnhealthySeconds=5",
        // The TSS fixtures' WRAPS history proof is set up as one large genesis
        // savepoint; disable the block size circuit breaker so genesis output is not
        // suppressed and the block stream can be validated. Multi-network nets get no block
        // node, so they keep a FILE writer
        "hapiTestClprMultinetwork" to
            "blockStream.writerMode=FILE,tss.hintsEnabled=true,tss.historyEnabled=true,blockStream.maxBlockSizeBytes=0",
    )

// Overridable per-task DEFAULTS. Unlike prCheckPropOverrides (delivered as node environment
// variables at config ordinal 300, which no spec can override), these are written into each
// node's application.properties (ordinal 100) — on by default, but a spec can still override
// them with overriding(...) / @ConfigOverride (network-properties override, ordinal 101).
// Used to enable CLPR by default for the CLPR tasks while letting the few negative suites
// disable it per-spec. CLPR uses the production gas ceiling so escrow does not reserve the
// much larger transaction gas allowance used by general HAPI contract tests. Embedded CLPR
// suites complete channels whose fixture manifests (SyncCommitteeProofs) advertise peers in
// 10.0.0.0/24, so that range is dialable there and those unreachable peers fail as UNAVAILABLE
// rather than as rejected destinations.
val prCheckDefaultOverrides =
    mapOf(
        "hapiTestClpr" to
            "clpr.enabled=true,accounts.clprAdmin=601,contracts.maxGasPerTransaction=15000000",
        "hapiTestClprEmbedded" to
            "clpr.enabled=true,accounts.clprAdmin=601,contracts.maxGasPerTransaction=15000000,clpr.additionalPeerEndpointCidrs=10.0.0.0/24",
        // Multinetwork cases install different bundle caps. Start below the smallest one at
        // genesis.
        "hapiTestClprMultinetwork" to
            "clpr.enabled=true,accounts.clprAdmin=601,contracts.maxGasPerTransaction=15000000," +
                "clpr.ledgerConfigurationFile=${layout.projectDirectory.file("src/main/resources/testSystemFiles/clprMultinetworkGenesis.json").asFile.absolutePath}",
    )
// -PhapiTestConfigProfile=pre-cutover (or env HAPI_TEST_CONFIG_PROFILE) runs the HAPI tasks in the
// pre-cutover world MATS ran before the defaults switched (used by XTS 829)
val hapiTestConfigProfile =
    providers
        .gradleProperty("hapiTestConfigProfile")
        .orElse(providers.environmentVariable("HAPI_TEST_CONFIG_PROFILE"))
        .getOrElse("")
// The pre-cutover production defaults (the writer is FILE_AND_GRPC in both worlds)
val preCutoverConfigValues =
    mapOf(
        "blockStream.streamMode" to "BOTH",
        "blockStream.enableCutover" to "false",
        "blockStream.streamWrappedRecordBlocks" to "true",
        "blockStream.buffer.isBufferPersistenceEnabled" to "false",
        "tss.forceMockSignatures" to "true",
    )
// The pins these tasks had while the pre-cutover values were the defaults
val preCutoverTaskOverrides =
    mapOf(
        "hapiTestAdhoc" to "tss.forceMockSignatures=false",
        "hapiTestCrypto" to "tss.forceMockSignatures=false",
        "hapiTestCryptoSerial" to "tss.forceMockSignatures=false",
        "hapiTestSmartContract" to "tss.historyEnabled=false",
        "hapiTestSmartContractSerial" to "tss.historyEnabled=false",
        "hapiTestRestart" to "tss.forceMockSignatures=false",
        "hapiTestWraps" to "tss.forceMockSignatures=false",
        "hapiTestNodeStaking" to "tss.forceMockSignatures=false",
        "hapiTestClprMultinetwork" to "tss.forceMockSignatures=false",
    )
val profileOverrides: Map<String, String> =
    when (hapiTestConfigProfile) {
        "" -> emptyMap()
        "pre-cutover" -> preCutoverConfigValues
        else -> throw GradleException("Unknown hapiTestConfigProfile '$hapiTestConfigProfile'")
    }
// These tasks deliberately run another world: records-only, pre-cutover, or per-test pins
val profileExemptTasks =
    setOf(
        "hapiTestMiscRecords",
        "hapiTestMiscRecordsSerial",
        "hapiTestCutover",
        "hapiTestPreCutover",
        "hapiTestBlockNodeCommunication",
        "hapiTestIssGrpc",
    )

fun profileAppliesTo(name: String, remote: Boolean) =
    profileOverrides.isNotEmpty() && !remote && name !in profileExemptTasks

fun String.toOverrideMap(): Map<String, String> =
    split(",")
        .filter { it.isNotBlank() }
        .associate { it.substringBefore("=") to it.substringAfter("=") }

// The pre-cutover profile and its task pins (if active), with prCheckPropOverrides on top; embedded
// networks have no block node and only fake TSS, so they keep FILE and mock signatures
fun hapiTestOverrides(name: String, embedded: Boolean, remote: Boolean): Map<String, String> {
    val overrides = linkedMapOf<String, String>()
    if (profileAppliesTo(name, remote)) {
        overrides.putAll(profileOverrides)
        preCutoverTaskOverrides[name]?.let { overrides.putAll(it.toOverrideMap()) }
    }
    prCheckPropOverrides[name]?.let { overrides.putAll(it.toOverrideMap()) }
    if (embedded) {
        overrides["blockStream.writerMode"] = "FILE"
        overrides["tss.forceMockSignatures"] = "true"
    }
    return overrides
}

// hapiTestRestart reconnects the same node repeatedly; the 10m production throttle would starve it.
// hapiTestPreCutover keeps these settings for the restart tests it took over from hapiTestRestart.
// hapiTestClprMultinetwork restarts single nodes while their peers keep running; OBSERVING lets a
// restarted node learn its latest self event from them before creating new ones, so it does not
// branch.
val prCheckPlatformOverrides =
    mapOf(
        "hapiTestRestart" to
            "platformStatus.observingStatusDelay=10s,reconnect.minimumTimeBetweenReconnects=10s",
        "hapiTestPreCutover" to
            "platformStatus.observingStatusDelay=10s,reconnect.minimumTimeBetweenReconnects=10s",
        "hapiTestClprMultinetwork" to "platformStatus.observingStatusDelay=10s",
    )
val prCheckPrepareUpgradeOffsets = mapOf("hapiTestAdhoc" to "PT300S")
// We don't want to run stream or log validation for these tasks
val prCheckWithoutStreamAndLogValidation =
    setOf(
        "hapiTestIss",
        "hapiTestIssGrpc",
        "hapiTestBlockNodeCommunication",
        "hapiTestGenesisSubProcess",
    ) + clprTasks
// Use to override the default network size for a specific test task
val prCheckNetSizeOverrides =
    mapOf(
        "hapiTestAdhoc" to "3",
        "hapiTestCrypto" to "3",
        "hapiTestCryptoSerial" to "3",
        "hapiTestToken" to "3",
        "hapiTestSimpleFees" to "3",
        "hapiTestSimpleFeesSerial" to "3",
        "hapiTestTokenSerial" to "3",
        "hapiTestSmartContract" to "3",
        "hapiTestSmartContractSerial" to "3",
        "hapiTestAtomicBatch" to "3",
        "hapiTestAtomicBatchSerial" to "3",
        "hapiTestStateThrottling" to "3",
        // A node may run a native WRAPS prover during proof construction; 3 nodes keeps
        // peak memory within the dedicated runner pool's limits
        "hapiTestWraps" to "3",
        "hapiTestCutover" to "3",
        "hapiTestNodeStaking" to "3",
    )
// Caps a concurrent task's JUnit pool: the fixed strategy adds compensation threads
// while tests block, up to parallelism + 256
val prCheckJunitMaxPoolSizes = mapOf("hapiTestToken" to 32, "hapiTestAtomicBatch" to 32)

val embeddedBaseTags =
    mapOf(
        "hapiTestMiscEmbedded" to "EMBEDDED&!(SIMPLE_FEES|CRYPTO|ATOMIC_BATCH)",
        "hapiTestSimpleFeesEmbedded" to "EMBEDDED&SIMPLE_FEES",
        "hapiTestCryptoEmbedded" to "EMBEDDED&CRYPTO",
        "hapiTestAtomicBatchEmbedded" to "EMBEDDED&ATOMIC_BATCH",
        "hapiTestClprEmbedded" to "EMBEDDED&CLPR",
    )
val prEmbeddedCheckTags = embeddedBaseTags.mapValues { (_, tags) -> "($tags)" }

val repeatableBaseTags = mapOf("hapiTestMiscRepeatable" to "REPEATABLE&!CRYPTO")
val prRepeatableCheckTags = repeatableBaseTags.mapValues { (_, tags) -> "($tags)" }

// Unlike other tests, these intentionally corrupt embedded state to test FAIL_INVALID
// code paths; hence we do not run LOG_VALIDATION after the test suite finishes
tasks.registerHapiTest(
    "test",
    "",
    "(INTEGRATION|STREAM_VALIDATION)",
    embeddedMode = "per-class",
    junitParallelMode = "same_thread",
    pinFileWriterAndMockSignatures = true,
)

registerTestSubprocess("testSubprocess", "") // standard tasks for local dev without tag filter

registerTestSubprocessConcurrent("testSubprocessConcurrent", "")

prCheckTags.forEach { (taskName, ciTagExpression) ->
    if (
        (taskName.contains("Crypto") ||
            taskName.contains("Token") ||
            taskName.contains("Misc") ||
            taskName.contains("TimeConsuming") ||
            taskName.contains("SimpleFees") ||
            taskName.contains("AtomicBatch") ||
            taskName.contains("SmartContract")) && !taskName.contains("Serial")
    ) {
        registerTestSubprocessConcurrent(taskName, ciTagExpression)
    } else {
        registerTestSubprocess(taskName, ciTagExpression)
    }
}

registerTestRemote("testRemote", "")

prRemoteCheckTags.forEach { (taskName, ciTagExpression) ->
    registerTestRemote(taskName, ciTagExpression)
}

registerTestEmbedded("testEmbedded", "")

prEmbeddedCheckTags.forEach { (taskName, ciTagExpression) ->
    registerTestEmbedded(taskName, ciTagExpression)
}

registerTestRepeatable("testRepeatable", "")

prRepeatableCheckTags.forEach { (taskName, ciTagExpression) ->
    registerTestRepeatable(taskName, ciTagExpression)
}

fun registerTestSubprocess(name: String, ciTagExpression: String) {
    tasks.registerHapiTest(
        name,
        ciTagExpression,
        "none()|!(EMBEDDED|REPEATABLE)",
        ciDefaultTags = "|STREAM_VALIDATION|LOG_VALIDATION)&!(EMBEDDED|REPEATABLE|ISS|ISS_GRPC",
        ciDefaultTagsWithoutStreamAndLogValidation = ")&!(EMBEDDED|REPEATABLE",
        excludeTags = "CONCURRENT_SUBPROCESS_VALIDATION",
        junitParallelMode = "same_thread",
        // There's nothing special about shard/realm 11.12, except that they are non-zero values.
        // We want to run all tests that execute as part of `testSubprocess`–that is to say,
        // the majority of the hapi tests - with a nonzero shard/realm
        // to maintain confidence that we haven't fallen back into the habit of assuming 0.0
        defaultShard = 11,
        defaultRealm = 12,
        // Note the 1/4 threshold for the restart check; DabEnabledUpgradeTest is a chaotic
        // churn of fast upgrades with heavy use of override networks, and there is a node
        // removal step that happens without giving enough time for the next hinTS scheme
        // to be completed, meaning a 1/3 threshold in the *actual* roster only accounts for
        // 1/4 total weight in the out-of-date hinTS verification key.
        hapiSpecHintsThresholdDenominator = if (name == "hapiTestRestart") "4" else "3",
        hapiSpecBlockStateproofVerificationOff = true,
    )
}

fun registerTestSubprocessConcurrent(name: String, ciTagExpression: String) {
    tasks.registerHapiTest(
        name,
        ciTagExpression,
        "none()|!(EMBEDDED|REPEATABLE|ISS|ISS_GRPC)",
        ciDefaultTags = "|CONCURRENT_SUBPROCESS_VALIDATION)&!(EMBEDDED|REPEATABLE|ISS|ISS_GRPC",
        ciDefaultTagsWithoutStreamAndLogValidation = ")&!(EMBEDDED|REPEATABLE",
        excludeTags = "SERIAL&!CONCURRENT_SUBPROCESS_VALIDATION",
        junitParallelMode = "concurrent",
        junitFixedParallelism = true,
        // There's nothing special about shard/realm 11.12, except that they are non-zero values.
        // We want to run all tests that execute as part of `testSubprocess`–that is to say,
        // the majority of the hapi tests - with a nonzero shard/realm
        // to maintain confidence that we haven't fallen back into the habit of assuming 0.0
        defaultShard = 11,
        defaultRealm = 12,
        hapiSpecSubprocessConcurrent = true,
        hapiSpecHintsThresholdDenominator = "3",
        hapiSpecBlockStateproofVerificationOff = true,
    )
}

fun registerTestRemote(name: String, ciTagExpression: String) {
    tasks.registerHapiTest(
        name,
        ciTagExpression,
        "none()|!(EMBEDDED|REPEATABLE)",
        ciDefaultTags = "&!(EMBEDDED|REPEATABLE)",
        junitParallelMode = "same_thread",
        hapiSpecRemote = true,
    )
}

// Runs tests against an embedded network that supports concurrent tests
fun registerTestEmbedded(name: String, ciTagExpression: String) {
    tasks.registerHapiTest(
        name,
        ciTagExpression,
        "none()|!(RESTART|ND_RECONNECT|UPGRADE|REPEATABLE|ONLY_SUBPROCESS|ISS|ISS_GRPC|CLPR|MULTINETWORK)",
        ciDefaultTags =
            "|STREAM_VALIDATION|LOG_VALIDATION)&!(INTEGRATION|ISS|ISS_GRPC|CLPR|MULTINETWORK",
        // Tell our launcher to target a concurrent embedded network
        embeddedMode = "concurrent",
        junitParallelMode = "same_thread",
        // Running all the tests that are executed in testEmbedded with 0 for shard and realm,
        // so we can maintain confidence that there are no regressions in the code.
        defaultShard = 0,
        defaultRealm = 0,
        pinFileWriterAndMockSignatures = true,
    )
}

// Runs tests against an embedded network that achieves repeatable results by running tests in a
// single thread
fun registerTestRepeatable(name: String, ciTagExpression: String) {
    tasks.registerHapiTest(
        name,
        ciTagExpression,
        "none()|!(RESTART|ND_RECONNECT|UPGRADE|EMBEDDED|NOT_REPEATABLE|ONLY_SUBPROCESS|ISS|ISS_GRPC|MULTINETWORK)",
        ciDefaultTags =
            "|STREAM_VALIDATION|LOG_VALIDATION)&!(INTEGRATION|ISS|ISS_GRPC|EMBEDDED|MULTINETWORK",
        embeddedMode = "repeatable",
        pinFileWriterAndMockSignatures = true,
    )
}

fun TaskContainer.registerHapiTest(
    name: String,
    ciTagExpression: String,
    defaultTags: String,
    ciDefaultTags: String? = null,
    ciDefaultTagsWithoutStreamAndLogValidation: String? = null,
    excludeTags: String? = null,
    embeddedMode: String? = null,
    // Surprisingly, the Gradle JUnitPlatformTestExecutionListener fails to gather result
    // correctly if test classes run in parallel (concurrent execution WITHIN a test class
    // is fine). So we need to force the test classes to run in the same thread. Luckily this
    // is not a huge limitation, as our test classes generally have enough non-leaky tests to
    // get a material speed up. See https://github.com/gradle/gradle/issues/6453.
    // That's why parallel mode is set to 'same_thread' for certain cases
    junitParallelMode: String? = null,
    junitFixedParallelism: Boolean = false,
    defaultShard: Int? = null,
    defaultRealm: Int? = null,
    hapiSpecSubprocessConcurrent: Boolean = false,
    hapiSpecHintsThresholdDenominator: String? = null,
    hapiSpecBlockStateproofVerificationOff: Boolean = false,
    hapiSpecRemote: Boolean = false,
    pinFileWriterAndMockSignatures: Boolean = false,
) {
    val hapiTest = if (name == "test") test else register<Test>(name)
    hapiTest {
        // Shared configuration of all test tasks
        testClassesDirs = sourceSets.main.get().output.classesDirs
        classpath = configurations.testRuntimeClasspath.get().plus(files(jar))

        if (!EnvAccess.isCiServer(providers))
            doNotTrackState("Don't skip execution of hapi test tasks locally")

        // Scale heap and processor count to match available resources
        jvmArgumentProviders.add(TestResourceArgumentsProvider())
        // Enable native access for hedera cryptography modules
        jvmArgs(
            "--enable-native-access=" +
                "com.hedera.common.nativesupport," +
                "com.hedera.cryptography.libsecp256k1," +
                "com.hedera.cryptography.libsodium",
        )
        // Isolate each subtask's working directory so logs are not overwritten
        systemProperty("hapi.spec.subtask.name", name)

        val testOverrides = hapiTestOverrides(name, embeddedMode != null, hapiSpecRemote)
        if (testOverrides.isNotEmpty()) {
            systemProperty(
                "hapi.spec.test.overrides",
                testOverrides.entries.joinToString(",") { (key, value) -> "$key=$value" },
            )
            // Embedded nodes run in this JVM, so the profile reaches them as system properties
            if (embeddedMode != null && profileAppliesTo(name, hapiSpecRemote)) {
                testOverrides.forEach { (key, value) -> systemProperty(key, value) }
            }
        }
        if (prCheckPlatformOverrides.containsKey(name)) {
            systemProperty("hapi.spec.platform.overrides", prCheckPlatformOverrides.getValue(name))
        }
        if (prCheckDefaultOverrides.containsKey(name)) {
            systemProperty(
                "hapi.spec.test.defaultOverrides",
                prCheckDefaultOverrides.getValue(name),
            )
        }
        if (prCheckPrepareUpgradeOffsets.containsKey(name)) {
            systemProperty(
                "hapi.spec.prepareUpgradeOffsets",
                prCheckPrepareUpgradeOffsets.getValue(name),
            )
        }
        if (prCheckStartPorts.containsKey(name)) {
            systemProperty("hapi.spec.initial.port", prCheckStartPorts.get(name))
        }
        if (name in setOf("hapiTestWraps", "hapiTestCutover")) {
            systemProperty("hapi.spec.assertAtLeastOneWraps", "true")
        }
        if (name == "hapiTestSimpleFeesEmbedded") {
            systemProperty("fees.createSimpleFeeSchedule", "true")
            systemProperty("fees.simpleFeesEnabled", "true")
        }
        val networkSize = prCheckNetSizeOverrides.getOrElse(name) { "4" }
        systemProperty("hapi.spec.network.size", networkSize)
        // Default quiet mode is "false" unless we are running in CI or set it explicitly to "true"
        systemProperty(
            "hapi.spec.quiet.mode",
            providers
                .systemProperty("hapi.spec.quiet.mode")
                .getOrElse(if (ciTagExpression.isNotBlank()) "true" else "false"),
        )
        // Embedded networks have no block node and only fake TSS services.
        if (pinFileWriterAndMockSignatures) {
            systemProperty("blockStream.writerMode", "FILE")
            systemProperty("tss.forceMockSignatures", "true")
        }
        // Pass a system property "KEY=VALUE" to the test JVM via "-PsysProp.KEY=VALUE"
        providers.gradlePropertiesPrefixedBy("sysProp.").get().forEach { (k, v) ->
            systemProperty(k.removePrefix("sysProp."), v)
        }

        // Configuration controlled by parameters
        useJUnitPlatform {
            if (ciDefaultTags == null) {
                includeTags(defaultTags)
            } else {
                includeTags(
                    if (ciTagExpression.isBlank()) defaultTags
                    // The single-network CLPR tasks run their own suites followed by log and
                    // stream validation against the shared network. Matched by task name, not by
                    // reading the tag expression as a string.
                    else if (name == "hapiTestClpr")
                        "(${ciTagExpression}|STREAM_VALIDATION|LOG_VALIDATION)&!(EMBEDDED|REPEATABLE|MULTINETWORK)"
                    else if (name == "hapiTestClprEmbedded")
                        "(${ciTagExpression}|STREAM_VALIDATION|LOG_VALIDATION)&!(INTEGRATION|ISS|MULTINETWORK)"
                    // We don't want to run stream or log validation for ISS or BLOCK_NODE; the
                    // multi-network CLPR task validates its network groups in its own
                    // MultiNetworkValidationTest instead
                    else if (
                        ciDefaultTagsWithoutStreamAndLogValidation != null &&
                            name in prCheckWithoutStreamAndLogValidation
                    )
                        "(${ciTagExpression}${ciDefaultTagsWithoutStreamAndLogValidation})"
                    else "(${ciTagExpression}${ciDefaultTags})",
                )
            }
            if (excludeTags != null) {
                excludeTags(excludeTags)
            }
        }
        if (junitParallelMode != null) {
            systemProperty("junit.jupiter.execution.parallel.enabled", true)
            systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
            systemProperty(
                "junit.jupiter.execution.parallel.mode.classes.default",
                junitParallelMode,
            )
            systemProperty(
                "junit.jupiter.testclass.order.default",
                "org.junit.jupiter.api.ClassOrderer\$OrderAnnotation",
            )
        }
        if (junitFixedParallelism) {
            val parallelismValue = if (networkSize.toInt() <= 3) 3 else 2
            systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
            systemProperty(
                "junit.jupiter.execution.parallel.config.fixed.parallelism",
                parallelismValue,
            )
            prCheckJunitMaxPoolSizes[name]?.let {
                systemProperty("junit.jupiter.execution.parallel.config.fixed.max-pool-size", it)
            }
        }
        // MULTINETWORK groups run in parallel with both CLASSES and METHODS concurrent. Per-network
        // serialization is JUnit's job via ClprNetworkLocksProvider (a @ResourceLock provider on
        // @MultiNetworkHapiTest): same-network readers overlap, a @MultiNetworkLeakyHapiTest writer
        // runs alone, and disjoint groups run in parallel. One worker per available processor; the
        // node budget in MultiNetworkGroupQueue, not this, limits how many networks run at once.
        if (name == "hapiTestClprMultinetwork") {
            systemProperty("junit.jupiter.execution.parallel.enabled", true)
            systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
            systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
            systemProperty("junit.jupiter.execution.parallel.config.strategy", "dynamic")
            systemProperty("junit.jupiter.execution.parallel.config.dynamic.factor", "1")
        }
        if (embeddedMode != null) {
            systemProperty("hapi.spec.embedded.mode", embeddedMode)
        }
        if (defaultShard != null) {
            systemProperty("hapi.spec.default.shard", defaultShard)
        }
        if (defaultRealm != null) {
            systemProperty("hapi.spec.default.realm", defaultRealm)
        }
        if (hapiSpecSubprocessConcurrent) {
            systemProperty("hapi.spec.subprocess.concurrent", "true")
        }
        if (hapiSpecHintsThresholdDenominator != null) {
            systemProperty("hapi.spec.hintsThresholdDenominator", hapiSpecHintsThresholdDenominator)
        }
        if (hapiSpecBlockStateproofVerificationOff) {
            systemProperty("hapi.spec.block.stateproof.verification", "false")
        }
        if (hapiSpecRemote) {
            systemProperty("hapi.spec.remote", "true")
            // Support overriding a single remote target network for all executing specs
            System.getenv("REMOTE_TARGET")?.let { systemProperty("hapi.spec.nodes.remoteYml", it) }
        }
    }
    // Our convention plugins put all test tasks into the 'build' group for easy access in IntelliJ.
    // Tasks that are primarily for CI execution are moved into a separate group here.
    if (ciTagExpression.isNotBlank()) {
        afterEvaluate { hapiTest { group = "hapi-test" } }
    }
}

application.mainClass = "com.hedera.services.bdd.suites.SuiteRunner"

tasks.fatModuleJar {
    archiveFileName.set("SuiteRunner.jar")
}

val rcdiffJar =
    tasks.register<FatModuleJar>("rcdiffJar") {
        modulePath.from(sourceSets["rcdiff"].runtimeClasspath)

        destinationDirectory = layout.projectDirectory.dir("rcdiff")
        archiveBaseName = "rcdiff"
        archiveVersion.unsetConvention()

        mainModule = "com.hedera.node.test.clients.rcdiff"
        mainClass = "com.hedera.services.rcdiff.RcDiffCmdWrapper"
    }
