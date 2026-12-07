package edu.illinois.cs.cs125.questioner.server

import com.mongodb.client.MongoCollection
import com.sun.management.HotSpotDiagnosticMXBean
import edu.illinois.cs.cs125.jeed.core.configureJeedLogging
import edu.illinois.cs.cs125.jeed.core.serializers.JeedSerializersModule
import edu.illinois.cs.cs125.questioner.lib.Language
import edu.illinois.cs.cs125.questioner.lib.Question
import edu.illinois.cs.cs125.questioner.lib.ResourceMonitoring
import edu.illinois.cs.cs125.questioner.lib.VERSION
import edu.illinois.cs.cs125.questioner.lib.server.Submission
import edu.illinois.cs.cs125.questioner.lib.warm
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.logging.toLogString
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.ObsoleteCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mu.KotlinLogging
import org.bson.BsonDocument
import java.lang.management.ManagementFactory
import java.lang.management.MemoryNotificationInfo
import java.lang.management.MemoryType
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import javax.management.NotificationEmitter
import javax.management.NotificationListener
import kotlin.math.floor
import kotlin.math.pow
import kotlin.system.exitProcess
import kotlin.system.measureTimeMillis
import kotlin.time.Duration.Companion.seconds
import edu.illinois.cs.cs125.jeed.core.warm as warmJeed
import kotlin.math.round as kotlinRound

internal val logger = KotlinLogging.logger {}

private const val QUESTIONER_LOGGER_NAME = "edu.illinois.cs.cs125.questioner"
private const val KTOR_LOGGER_NAME = "ktor.application"

/**
 * LOG_LEVEL is written with SLF4J's level names, which java.util.logging spells differently.
 * Unrecognized values fall back to DEBUG, matching what logback's Level.toLevel did.
 */
private fun logLevelOf(name: String) = when (name.uppercase()) {
    "TRACE" -> Level.FINEST
    "DEBUG" -> Level.FINE
    "INFO" -> Level.INFO
    "WARN" -> Level.WARNING
    "ERROR" -> Level.SEVERE
    else -> Level.FINE
}

internal val questionCacheSize = (System.getenv("QUESTIONER_QUESTION_CACHE_SIZE")?.toLong() ?: 16L) + 1
private val warmQuestion = System.getenv("QUESTIONER_WARM_QUESTION") ?: "hello-world"

private val runtime: Runtime = Runtime.getRuntime()

private fun totalMemoryMB() = (runtime.totalMemory().toFloat() / 1024.0 / 1024.0).toInt()
private fun freeMemoryMB() = (runtime.freeMemory().toFloat() / 1024.0 / 1024.0).toInt()
private fun usedMemoryMB() = (totalMemoryMB() - freeMemoryMB()).coerceAtLeast(0)
private fun memoryPercent() = (usedMemoryMB().toFloat() / totalMemoryMB().toFloat() * 100.0).toInt()
private fun printMemory() = "Heap ${memoryPercent()}% (${usedMemoryMB()} / ${totalMemoryMB()})"

private fun Double.round(decimals: Int) = 10.0.pow(decimals)
    .let { multiplier -> kotlinRound(this * multiplier) / multiplier }

@Suppress("LongMethod")
fun Application.questioner(
    testingQuestions: Map<String, Question>? = null,
    testingCollection: MongoCollection<BsonDocument>? = null,
) {
    val callStartTime = AttributeKey<Long>("CallStartTime")
    val counter = AtomicInteger()

    intercept(ApplicationCallPipeline.Setup) {
        call.attributes.put(callStartTime, Instant.now().toEpochMilli())
    }

    install(CallLogging) {
        // ktor 3.5's CallLogging calls AnsiConsole.systemInstall() when colours are enabled, which
        // replaces System.out with a jansi stream writing straight to the file descriptor without
        // forwarding. That bypasses Jeed's sandbox redirect, so submitted code's output escapes to
        // the console and, worse, is never captured for grading.
        disableDefaultColors()
        filter { call ->
            call.request.path() != "/version" && !(call.request.httpMethod.value == "GET" && call.request.path() == "/")
        }
        format { call ->
            val startTime = call.attributes.getOrNull(callStartTime)
            "${call.response.status()}: ${call.request.toLogString()} ${
                if (startTime != null) {
                    Instant.now().toEpochMilli() - startTime
                } else {
                    ""
                }
            }"
        }
    }
    install(ContentNegotiation) {
        json(
            Json {
                serializersModule = JeedSerializersModule
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = false
            },
        )
    }
    routing {
        get("/") {
            call.respond(Status())
        }
        get("/version") {
            call.respond(VERSION)
        }
        post("/") {
            val submitted = Instant.now()
            val runCount = counter.incrementAndGet()

            val submission = call.receive<Submission>()
            // Loading a question and testing a submission both block: MongoDB reads, compilation, and
            // in-process test harness work. Keep them off the call-handler threads so /version stays
            // responsive to the kubelet probes while submissions run.
            val question = withContext(Dispatchers.IO) {
                submission.getQuestion(testingQuestions, testingCollection)
            }
            if (question == null) {
                logger.warn { "$runCount: Question not found for contentHash: ${submission.contentHash}" }
                return@post call.respond(HttpStatusCode.NotFound)
            }

            val validated = when (submission.type) {
                Submission.SubmissionType.SOLVE -> question.validated
                Submission.SubmissionType.TESTTESTING -> question.testTestingValidated && question.validationResults?.canTestTest == true
            }
            if (!validated) {
                logger.warn { "$runCount: Question not validated: ${question.fullPath} (type: ${submission.type})" }
                return@post call.respond(HttpStatusCode.BadRequest)
            }

            @Suppress("TooGenericExceptionCaught")
            try {
                val startMemory = freeMemoryMB()
                val response = withContext(Dispatchers.IO) { submission.test(question) }
                call.respond(response)
                val endMemory = freeMemoryMB()
                logger.trace(
                    "$runCount: ${question.fullPath}: $startMemory -> $endMemory (${
                        Instant.now().toEpochMilli() - submitted.toEpochMilli()
                    }, ${response.duration})",
                )
                logger.trace("Cache hit rate: ${questionCache.stats().hitRate()} (Size $questionCacheSize)")
            } catch (e: StackOverflowError) {
                logger.error(e) { "$runCount: StackOverflowError testing ${question.fullPath}" }
                call.respond(HttpStatusCode.BadRequest)
            } catch (e: Error) {
                logger.error(e) { "$runCount: Fatal error testing ${question.fullPath}, halting: $submission" }
                // Firm shutdown
                Runtime.getRuntime().halt(-1)
            } catch (e: Throwable) {
                logger.warn(e) { "$runCount: Exception testing ${question.fullPath}" }
                call.respond(HttpStatusCode.BadRequest)
            }
        }
    }
}

/**
 * Loads the warm question, or returns null and logs why not. A lookup failure says nothing about
 * whether this server can grade: submissions find their questions by content hash, not by path.
 */
@Suppress("TooGenericExceptionCaught")
internal fun loadWarmQuestion(
    path: String,
    collection: MongoCollection<BsonDocument> = questionerCollection,
): Question? = try {
    getQuestionByPath(path, collection)?.apply {
        check(published.languages.contains(Language.java)) { "Warm question $path should support Java" }
        check(published.languages.contains(Language.kotlin)) { "Warm question $path should support Kotlin" }
    } ?: error("Warm question $path not found")
} catch (e: Exception) {
    logger.error { "Couldn't load warm question $path: $e" }
    null
}

private var lastWarmQuestion: Question? = null

/**
 * The heartbeat restarts the server when this throws, so only a warm-up that fails should throw.
 * When the warm question can't be loaded, warm with the last one that could, or skip until one
 * loads: restarting would not fix the data, and on 2026-12-07 a duplicate warm question restarted
 * every backend in a loop while nothing was graded.
 */
suspend fun doWarm() {
    val question = loadWarmQuestion(warmQuestion)?.also { lastWarmQuestion = it }
        ?: lastWarmQuestion?.also { logger.warn { "Warming with the last warm question that loaded" } }
    if (question == null) {
        logger.error { "Skipping warm-up: warm question $warmQuestion has not loaded yet" }
        return
    }
    warm(question)
}

@OptIn(DelicateCoroutinesApi::class, ObsoleteCoroutinesApi::class)
fun main(@Suppress("unused") unused: Array<String>) {
    ResourceMonitoring.ensureAgentActivated()

    check(System.getenv("QUESTIONER_MAX_CONCURRENCY") != null) {
        "Please set the QUESTIONER_MAX_CONCURRENCY environment variable"
    }

    check(System.getenv("QUESTIONER_TEST_TIMEOUT_MS") != null) {
        "Please set the QUESTIONER_TEST_TIMEOUT_MS environment variable"
    }

    check(System.getenv("QUESTIONER_TESTTEST_TIMEOUT_MS") != null) {
        "Please set the QUESTIONER_TESTTEST_TIMEOUT_MS environment variable"
    }

    // Before anything logs. Mirrors the levels the old logback.xml set: questioner at debug,
    // everything else at warn, with Jeed inheriting that warn rather than its own default.
    configureJeedLogging(
        jeedLevel = Level.WARNING,
        rootLevel = Level.WARNING,
        loggerLevels = mapOf(
            QUESTIONER_LOGGER_NAME to Level.FINE,
            KTOR_LOGGER_NAME to Level.INFO,
            logger.name to (System.getenv("LOG_LEVEL")?.let { logLevelOf(it) } ?: Level.INFO),
        ),
    )

    logger.info { Status().toJson() }

    val memoryLimitThreshold = System.getenv("MEMORY_LIMIT_THRESHOLD")?.toDoubleOrNull() ?: 0.8
    val memoryLimitAction = System.getenv("MEMORY_LIMIT_ACTION") ?: "ignore"

    ManagementFactory.getMemoryPoolMXBeans()
        .find { bean -> bean.type == MemoryType.HEAP && bean.isUsageThresholdSupported }
        ?.also { bean ->
            val threshold = floor(bean.usage.max * memoryLimitThreshold).toLong()
            logger.trace("Setting memory collection threshold to $threshold")
            bean.collectionUsageThreshold = threshold
            val listener = NotificationListener { notification, _ ->
                if (notification.type == MemoryNotificationInfo.MEMORY_COLLECTION_THRESHOLD_EXCEEDED) {
                    if (memoryLimitAction == "reboot") {
                        logger.error("Memory threshold exceeded, rebooting as requested")
                        exitProcess(-1)
                    } else if (memoryLimitAction == "warn") {
                        logger.warn("Memory threshold exceeded")
                    }
                }
            }
            (ManagementFactory.getMemoryMXBean() as NotificationEmitter).addNotificationListener(listener, null, null)
        } ?: logger.warn("Memory management interface not found")

    logger.info("Warming Jeed")
    runBlocking {
        try {
            warmJeed(2, failLint = false)
        } catch (e: Exception) {
            logger.error("Warming Jeed failed: $e")
            exitProcess(-1)
        }
    }

    logger.info("Starting questioner server (log level ${Logger.getLogger(logger.name).level})")

    val heartbeatInterval = System.getenv("HEARTBEAT_INTERVAL_SEC")?.toLong() ?: 300L
    flow {
        for (i in generateSequence(0) { it + 1 }) {
            emit(i)
            delay(heartbeatInterval.seconds)
        }
    }.map { index ->
        val warmTime = measureTimeMillis {
            try {
                runBlocking { doWarm() }
            } catch (e: Exception) {
                logger.error("Questioner warm-up failed: $e. Restarting.")
                exitProcess(-1)
            }
            System.getenv("DUMP_AFTER_HEARTBEAT")?.also {
                val heapDumpName = """questioner_${index.toString().padStart(6)}_${
                    ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_INSTANT)
                }.hprof"""
                logger.debug("Dumping heap")
                ManagementFactory.newPlatformMXBeanProxy(
                    ManagementFactory.getPlatformMBeanServer(),
                    "com.sun.management:type=HotSpotDiagnostic",
                    HotSpotDiagnosticMXBean::class.java,
                ).dumpHeap(Path.of(System.getProperty("java.io.tmpdir"), heapDumpName).toString(), false)
            }
        }
        logger.trace("Questioner heartbeat $index completed in ${(warmTime / 1000.0).round(1)}s. ${printMemory()}. Cache ${questionCache.estimatedSize()} / $questionCacheSize.")
    }.launchIn(GlobalScope)

    embeddedServer(Netty, port = 8888, module = Application::questioner).start(wait = true)
}
