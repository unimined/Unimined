package xyz.wagyourtail.unimined.api.util

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.logging.Logger
import org.gradle.api.model.ObjectFactory
import org.gradle.util.GradleVersion
import xyz.wagyourtail.unimined.api.spec.CheckLevel

/**
 * Gradle Problems API routing — warnings Unimined emits get a
 * `ProblemId` (`unimined/<id>`) so they surface in Gradle's problems
 * report, IDE integrations, and `build/reports/problems`, not only
 * the console.
 *
 * The API is incubating since Gradle 8.6 — the plugin must still run
 * on older Gradle in era fixtures, so the API-touching path lives in
 * an isolated object the JVM only loads past the version gate; below
 * the floor the warning is logger-only.
 */
object UniminedProblems {

    private val PROBLEMS_MIN = GradleVersion.version("8.6")

    /** Report a [severity]-level problem under `unimined/<id>`.
     *  Always logs too — the problems report is an opt-in surface;
     *  console readers still need the line. */
    fun report(
        logger: Logger,
        objects: ObjectFactory,
        id: String,
        summary: String,
        details: String? = null,
        severity: Severity = Severity.WARNING
    ) {
        if (GradleVersion.current().baseVersion >= PROBLEMS_MIN &&
            ProblemsApi.SUPPORTED
        ) {
            ProblemsApi.report(objects, id, summary, details, severity)
        }
        logger.warn(
            "[Unimined] $summary${details?.let { " — $it" } ?: ""}"
        )
    }

    /** [report] keyed off a [Project] — the common call shape. */
    fun report(
        logger: Logger,
        project: Project,
        id: String,
        summary: String,
        details: String? = null,
        severity: Severity = Severity.WARNING
    ) = report(logger, project.objects, id, summary, details, severity)

    /**
     * Report an ERROR-severity problem, then fail the build with a
     * [GradleException] carrying the same text — the problems report
     * gets a category/heading for the failure while the exception
     * still propagates exactly like a raw `error(...)` did.
     */
    fun fail(
        logger: Logger,
        objects: ObjectFactory,
        id: String,
        summary: String,
        details: String? = null
    ): Nothing {
        report(logger, objects, id, summary, details, Severity.ERROR)
        throw GradleException(
            "$summary${details?.let { " — $it" } ?: ""}")
    }

    /** [fail] keyed off a [Project] — the common call shape. */
    fun fail(
        logger: Logger,
        project: Project,
        id: String,
        summary: String,
        details: String? = null
    ): Nothing = fail(logger, project.objects, id, summary, details)

    enum class Severity { WARNING, ERROR }

    /** Isolated so its `org.gradle.api.problems` references only link
     *  on Gradle ≥ 8.6 — the class is never touched below the floor. */
    private object ProblemsApi {

        /**
         * The incubating API shifted shape across releases, so no
         * single version gate covers it — probe the exact methods
         * this impl links instead:
         *  - 8.6–8.10: `Problems.forNamespace` era, the reporter has
         *    only `reporting`/`throwing` — no problem ids at all
         *  - 8.11: `getReporter()` replaces `forNamespace`
         *  - 8.13: `report(ProblemId, …)` and `ProblemId.create` land
         *  - 9.9.0: `Problems.getGroups()` root registry lands
         * Below 8.13 [SUPPORTED] is false and the report degrades to
         * the logger line every caller still emits. Linkage errors
         * are throwables too — a missing `ProblemId` class on the
         * oldest releases must not escape the probe.
         */
        val SUPPORTED: Boolean = try {
            org.gradle.api.problems.Problems::class.java
                .getMethod("getReporter")
            org.gradle.api.problems.ProblemReporter::class.java
                .getMethod(
                    "report",
                    org.gradle.api.problems.ProblemId::class.java,
                    org.gradle.api.Action::class.java
                )
            true
        } catch (t: Throwable) {
            false
        }

        /** `Problems.getGroups()` exists only on Gradle 9.9+. */
        private val HAS_GROUPS: Boolean = try {
            org.gradle.api.problems.Problems::class.java
                .getMethod("getGroups")
            true
        } catch (t: Throwable) {
            false
        }

        fun report(
            objects: ObjectFactory,
            id: String,
            summary: String,
            details: String?,
            severity: Severity
        ) {
            val problems = objects
                .newInstance(Holder::class.java).problems
            val sev = when (severity) {
                Severity.WARNING -> org.gradle.api.problems.Severity
                    .WARNING
                Severity.ERROR -> org.gradle.api.problems.Severity.ERROR
            }
            @Suppress("DEPRECATION")
            problems.reporter.report(
                org.gradle.api.problems.ProblemId.create(
                    "unimined/$id", summary,
                    uniminedGroup(problems)
                )
            ) { spec ->
                spec.details(details ?: summary)
                    .severity(sev)
            }
        }

        /**
         * The `unimined` group — namespaced under the `others` root
         * where the root-group registry exists (Gradle 9.9+), the
         * deprecated static factory below that: pre-9.9 the 2-arg
         * `ProblemGroup.create` is the only way to build a group, and
         * it exists on every release with the reporter API. The 9.9+
         * branch links `getGroups()` lazily — it never executes (and
         * so never resolves) on runtimes without it.
         */
        private fun uniminedGroup(
            problems: org.gradle.api.problems.Problems
        ): org.gradle.api.problems.ProblemGroup =
            if (HAS_GROUPS) {
                // `others` root → namespaced second-level group
                problems.groups.others.group("unimined")
            } else {
                @Suppress("DEPRECATION")
                org.gradle.api.problems.ProblemGroup
                    .create("unimined", "Unimined")
            }

        /** Service-injection carrier — `Problems` isn't an extension;
         *  Gradle injects it into `objects.newInstance` classes. */
        abstract class Holder
        @javax.inject.Inject constructor() {
            @get:javax.inject.Inject
            abstract val problems: org.gradle.api.problems.Problems
        }
    }
}

/** Report a Gradle problem (`unimined/<id>`) — Problems API where the
 *  running Gradle supports it, plain `[Unimined]` warn otherwise.
 *  See [UniminedProblems.report]. */
fun Project.reportProblem(
    id: String,
    summary: String,
    details: String? = null,
    severity: UniminedProblems.Severity = UniminedProblems.Severity.WARNING,
    logger: Logger = this.logger
) = UniminedProblems.report(logger, this, id, summary, details, severity)

/** Report an ERROR-severity problem then throw it — replaces a raw
 *  `throw GradleException(...)` on user-facing failure paths so the
 *  failure also lands in the problems report under `unimined/<id>`.
 *  See [UniminedProblems.fail]. */
fun Project.failProblem(
    id: String,
    summary: String,
    details: String? = null,
    logger: Logger = this.logger
): Nothing = UniminedProblems.fail(logger, this, id, summary, details)

/** Emit a strict-check finding per [level] — [CheckLevel.ERROR] throws
 *  via [failProblem], [CheckLevel.WARN] reports via [reportProblem],
 *  [CheckLevel.OFF] ignores. Shared dispatch for Unimined's opt-out
 *  validations so every named check honors the same level semantics. */
fun Project.strictCheck(
    level: CheckLevel,
    id: String,
    summary: String,
    details: String? = null
) {
    when (level) {
        CheckLevel.OFF -> {}
        CheckLevel.WARN -> reportProblem(id, summary, details)
        CheckLevel.ERROR -> failProblem(id, summary, details)
    }
}
