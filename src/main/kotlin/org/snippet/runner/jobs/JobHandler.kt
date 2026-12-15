package org.snippet.runner.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.snippet.runner.common.error.ApiException
import org.snippet.runner.common.logging.CorrelationIdFilter
import org.snippet.runner.common.streams.StreamClient
import org.snippet.runner.common.streams.StreamEntry
import org.snippet.runner.common.streams.StreamHandler
import org.snippet.runner.common.streams.StreamProperties
import org.snippet.runner.printscript.FormatResponse
import org.snippet.runner.printscript.LintResponse
import org.snippet.runner.printscript.PrintScriptRunner
import org.snippet.runner.printscript.ValidationResult
import java.util.UUID

/**
 * Runs each job of `snippet:jobs` with the same adapter the HTTP endpoints use and publishes its
 * result to `snippet:results`. The worker acks the job only after this returns, i.e. after the
 * result is in Redis.
 *
 * Bad input (an unsupported version, invalid rules, code that doesn't parse for LINT/FORMAT) is a
 * `FAILED` result right away: retrying gives the same answer. Anything else (Redis down, a bug)
 * propagates, so the job stays pending and is retried until it's discarded.
 */
class JobHandler(
    private val runner: PrintScriptRunner,
    private val streams: StreamClient,
    private val properties: StreamProperties,
    private val json: ObjectMapper,
) : StreamHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun handle(entry: StreamEntry) {
        withCorrelationId(entry) { correlationId ->
            val message = parse(entry) ?: return@withCorrelationId
            val (type, job) = message
            log.info(
                "Received {} job {} of snippet {} from {} (entry {}): PrintScript {}, {} chars of code, {} rules",
                type,
                job.jobId,
                job.snippetId,
                Streams.JOBS,
                entry.id,
                job.version,
                job.content.length,
                job.rules.size,
            )
            val startedAt = System.nanoTime()
            val result =
                try {
                    val outcome = run(type, job)
                    log.info(
                        "Ran {} job {} of snippet {} in {} ms: {}",
                        type,
                        job.jobId,
                        job.snippetId,
                        millisSince(startedAt),
                        describe(outcome),
                    )
                    JobResult(job.jobId, job.snippetId, ResultStatus.OK, result = outcome)
                } catch (e: ApiException) {
                    log.warn(
                        "{} job {} of snippet {} was rejected after {} ms, so its result is FAILED (retrying would give the same answer): {}",
                        type,
                        job.jobId,
                        job.snippetId,
                        millisSince(startedAt),
                        e.message,
                    )
                    JobResult(job.jobId, job.snippetId, ResultStatus.FAILED, error = e.message)
                }
            publish(correlationId, type, result)
        }
    }

    override fun discard(
        entry: StreamEntry,
        deliveries: Long,
    ) {
        withCorrelationId(entry) { correlationId ->
            val (type, job) = parse(entry) ?: return@withCorrelationId
            val error = "Gave up after $deliveries deliveries"
            publish(correlationId, type, JobResult(job.jobId, job.snippetId, ResultStatus.FAILED, error = error))
        }
    }

    private fun run(
        type: JobType,
        job: Job,
    ): Any =
        when (type) {
            JobType.VALIDATE -> {
                runner.validate(job.content, job.version)
            }

            JobType.LINT -> {
                LintResponse(runner.lint(job.content, job.version, job.rules))
            }

            JobType.FORMAT -> {
                FormatResponse(runner.format(job.content, job.version, job.rules))
            }

            JobType.TEST -> {
                val result = runner.test(job.content, job.version, job.inputs, job.expectedOutputs)
                TestJobResult(job.testId, if (result.passed) "success" else "fail", result.outputs)
            }
        }

    private fun publish(
        correlationId: String,
        type: JobType,
        result: JobResult,
    ) {
        val fields =
            mapOf(
                Streams.TYPE to type.name,
                Streams.CORRELATION_ID to correlationId,
                Streams.PAYLOAD to json.writeValueAsString(result),
            )
        val entryId = streams.add(Streams.RESULTS, fields, properties.maxLength)
        log.info(
            "Published the {} result of {} job {} of snippet {} to {} (entry {}); the Snippet Service takes it from there",
            result.status,
            type,
            result.jobId,
            result.snippetId,
            Streams.RESULTS,
            entryId,
        )
    }

    private fun millisSince(startedAt: Long) = (System.nanoTime() - startedAt) / 1_000_000

    /** What a result says, in words, for the log: counts instead of the code or the outputs. */
    private fun describe(outcome: Any): String =
        when (outcome) {
            is ValidationResult -> {
                if (outcome.valid) "the code is valid" else "the code is invalid, ${outcome.diagnostics.size} diagnostics"
            }

            is LintResponse -> "${outcome.violations.size} lint violations"
            is FormatResponse -> "formatted to ${outcome.content.length} chars"
            is TestJobResult -> "test ${outcome.testId} ${outcome.status}, ${outcome.outputs.size} outputs"
            else -> outcome.javaClass.simpleName
        }

    /** null (logged) when the entry can't be understood: without a jobId there is nobody to answer, so it's just acked. */
    private fun parse(entry: StreamEntry): Pair<JobType, Job>? {
        val type = JobType.entries.find { it.name == entry.fields[Streams.TYPE] }
        val job = runCatching { json.readValue<Job>(entry.fields[Streams.PAYLOAD].orEmpty()) }.getOrNull()
        if (type == null || job == null) {
            log.error("Dropping malformed job {} (type {})", entry.id, entry.fields[Streams.TYPE])
            return null
        }
        return type to job
    }

    /**
     * Runs [block] with the job's correlation id in the MDC, so its log lines and its result carry it.
     * A job without one (it shouldn't happen) gets a new one, so its result can still be followed.
     */
    private inline fun withCorrelationId(
        entry: StreamEntry,
        block: (String) -> Unit,
    ) {
        val correlationId = entry.fields[Streams.CORRELATION_ID]?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        MDC.put(CorrelationIdFilter.MDC_KEY, correlationId)
        try {
            block(correlationId)
        } finally {
            MDC.remove(CorrelationIdFilter.MDC_KEY)
        }
    }
}
