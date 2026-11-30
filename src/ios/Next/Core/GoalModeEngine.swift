import Foundation

/// Status of an autonomous `/goal` execution in a conversation.
enum GoalStatus: String, Codable, Equatable, Sendable {
    case active
    case completed
    case cancelled

    var isTerminal: Bool { self != .active }
}

/// Snapshot of a single autonomous goal run, matching Antigravity's `/goal` model.
struct GoalRecord: Identifiable, Codable, Equatable, Sendable {
    let id: String
    let objective: String
    var status: GoalStatus
    let startedAt: Date
    var endedAt: Date?
    var continuationCount: Int
    var summary: String?
    var evidence: [String]

    var isActive: Bool { status == .active }

    func elapsedSeconds(now: Date = Date()) -> TimeInterval {
        let end = endedAt ?? now
        return max(0, end.timeIntervalSince(startedAt))
    }
}

/// Parsed user intent from a `/goal ...` composer command.
enum GoalSlashAction: Equatable, Sendable {
    case start(objective: String)
    case cancel
    case status
    case showUsage
}

/// Validated arguments from a `finish_goal` tool call.
struct FinishGoalCall: Equatable, Sendable {
    let status: GoalStatus
    let summary: String
    let evidence: [String]
}

/// Pure Foundation engine for Autonomous Goal Mode (`/goal`) and `finish_goal` validation.
enum GoalModeEngine {
    /// Unique prefix inside hidden `<system-reminder>` nudges so `RawMessage.isInternalUserNudgeText`
    /// hides them across restarts identically to `scheduledResumeNudgeText`.
    static let stopHookMarker = "[GOAL_STOP_HOOK]"
    static let finishToolName = "finish_goal"

    static func parseSlashInput(_ rawText: String) -> GoalSlashAction? {
        let trimmed = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("/") || trimmed.hasPrefix("／") else { return nil }
        let body = String(trimmed.dropFirst())
        let parts = body.split(maxSplits: 1, whereSeparator: \.isWhitespace)
        guard let first = parts.first else { return nil }
        guard String(first).lowercased() == "goal" else { return nil }
        let rest = parts.count > 1
            ? String(parts[1]).trimmingCharacters(in: .whitespacesAndNewlines)
            : ""
        if rest.isEmpty { return .showUsage }
        switch rest.lowercased() {
        case "cancel", "stop", "abort", "off", "clear":
            return .cancel
        case "status", "info", "list", "history":
            return .status
        default:
            return .start(objective: rest)
        }
    }

    static func createGoal(objective: String, now: Date = Date()) -> GoalRecord {
        GoalRecord(
            id: "goal_\(Int(now.timeIntervalSince1970 * 1000))_\(UUID().uuidString.prefix(6))",
            objective: objective.trimmingCharacters(in: .whitespacesAndNewlines),
            status: .active,
            startedAt: now,
            endedAt: nil,
            continuationCount: 0,
            summary: nil,
            evidence: []
        )
    }

    /// Start `newGoal` in `history`, cancelling any previously active goal (single-active-goal rule).
    static func activateInHistory(_ history: [GoalRecord], newGoal: GoalRecord, now: Date? = nil) -> [GoalRecord] {
        let endTime = now ?? newGoal.startedAt
        var updated = history.map { existing -> GoalRecord in
            guard existing.isActive else { return existing }
            var copy = existing
            copy.status = .cancelled
            copy.endedAt = endTime
            if copy.summary == nil {
                copy.summary = "Superseded by a new /goal request."
            }
            return copy
        }
        updated.append(newGoal)
        return updated
    }

    static func completeActiveInHistory(
        _ history: [GoalRecord],
        summary: String,
        evidence: [String],
        now: Date = Date()
    ) -> (GoalRecord?, [GoalRecord]) {
        guard let idx = history.lastIndex(where: { $0.isActive }) else {
            return (nil, history)
        }
        var next = history
        var completed = next[idx]
        completed.status = .completed
        completed.endedAt = now
        completed.summary = summary.trimmingCharacters(in: .whitespacesAndNewlines)
        completed.evidence = evidence
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        next[idx] = completed
        return (completed, next)
    }

    static func cancelActiveInHistory(
        _ history: [GoalRecord],
        reason: String,
        now: Date = Date()
    ) -> (GoalRecord?, [GoalRecord]) {
        guard let idx = history.lastIndex(where: { $0.isActive }) else {
            return (nil, history)
        }
        var next = history
        var cancelled = next[idx]
        cancelled.status = .cancelled
        cancelled.endedAt = now
        let cleaned = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        cancelled.summary = cleaned.isEmpty ? "Cancelled by user." : cleaned
        next[idx] = cancelled
        return (cancelled, next)
    }

    static func incrementContinuationInHistory(_ history: [GoalRecord]) -> (GoalRecord?, [GoalRecord]) {
        guard let idx = history.lastIndex(where: { $0.isActive }) else {
            return (nil, history)
        }
        var next = history
        next[idx].continuationCount += 1
        return (next[idx], next)
    }

    static func buildSystemPromptFragment(for goal: GoalRecord, now: Date = Date()) -> String {
        let elapsed = formatDuration(seconds: goal.elapsedSeconds(now: now))
        return """
        <goal_mode>
        AUTONOMOUS GOAL MODE IS ACTIVE (started via /goal).
        - Objective: \(goal.objective)
        - Elapsed: \(elapsed) · Continuations: \(goal.continuationCount)

        Operating rules:
        1. Long-horizon autonomy: This task is intended to run thoroughly until the objective is completely fulfilled without pausing to ask "should I continue?" after intermediate steps.
        2. No premature stops: If you attempt to end your turn without finishing the goal, the host stop hook will intercept the stop and prompt you to audit your work and continue.
        3. Evidence-based completion: Before finishing, re-read the original objective and map EVERY deliverable and acceptance criterion to concrete, verifiable evidence (actual file contents, executed test results, build exit codes, or command outputs — never assume effort equals completion).
        4. Subagents: If you delegate work to background subagents, you may pause while they run; Goal Mode remains active and waits for helpers to finish normally.
        5. Ending the goal: Once every deliverable is verified with concrete evidence, call `finish_goal` with `status="completed"`, a concise `summary`, and `evidence`, then deliver your final response. If the user explicitly asks you to stop or cancel, call `finish_goal` with `status="cancelled"`.
        6. Permissions unchanged: Goal Mode changes only your stopping behavior — all normal tool permissions, read-only guards, and user approval rules still apply.
        </goal_mode>
        """
    }

    static func buildStopHookReminder(for goal: GoalRecord, now: Date = Date()) -> String {
        let elapsed = formatDuration(seconds: goal.elapsedSeconds(now: now))
        return """
        <system-reminder>\(stopHookMarker) Autonomous Goal Mode is still ACTIVE — premature stop intercepted.
        - Continuation: #\(goal.continuationCount)
        - Time spent so far: \(elapsed)
        - Original objective: \(goal.objective)

        Audit your work before finishing:
        1. Re-read the original objective above and build a checklist of every requested deliverable and acceptance criterion.
        2. Confirm each deliverable against concrete, observed output (real file contents, passing tests, successful build logs) rather than assuming effort equals completion.
        3. If anything is missing, unverified, or failing, continue working and fix it now.
        4. Only when every deliverable is verified with concrete evidence, call `finish_goal` with `status="completed"`, `summary`, and `evidence`. If the user explicitly asked to stop, call `finish_goal` with `status="cancelled"`.</system-reminder>
        """
    }

    static func isStopHookReminderText(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.hasPrefix("<system-reminder>\(stopHookMarker)") &&
            trimmed.hasSuffix("</system-reminder>")
    }

    static func formatDuration(seconds: TimeInterval) -> String {
        let total = max(0, Int(seconds))
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let secs = total % 60
        if hours > 0 {
            return String(format: "%dh %02dm", hours, minutes)
        } else if minutes > 0 {
            return String(format: "%dm %02ds", minutes, secs)
        } else {
            return "\(secs)s"
        }
    }

    static func formatStatusSummary(history: [GoalRecord], now: Date = Date()) -> String {
        guard !history.isEmpty else {
            return "No goals in this conversation yet. Use `/goal <objective>` to start an autonomous goal."
        }
        var lines: [String] = []
        if let active = history.last(where: { $0.isActive }) {
            lines.append("Active Goal: \(active.objective)")
            lines.append("Elapsed: \(formatDuration(seconds: active.elapsedSeconds(now: now))) · Continuations: \(active.continuationCount)")
        } else {
            lines.append("No active goal.")
        }
        lines.append("Conversation goals (\(history.count)):")
        for g in history.suffix(5).reversed() {
            let badge: String
            switch g.status {
            case .active: badge = "ACTIVE"
            case .completed: badge = "COMPLETED"
            case .cancelled: badge = "CANCELLED"
            }
            let flat = g.objective
                .components(separatedBy: .whitespacesAndNewlines)
                .filter { !$0.isEmpty }
                .joined(separator: " ")
            let snippet = flat.count > 64 ? String(flat.prefix(63)) + "…" : flat
            let dur = formatDuration(seconds: g.elapsedSeconds(now: now))
            let cont = g.continuationCount > 0 ? ", #\(g.continuationCount)" : ""
            lines.append("• [\(badge)] \(snippet) (\(dur)\(cont))")
        }
        return lines.joined(separator: "\n")
    }

    /// Parse & validate `finish_goal` arguments against the current active goal.
    static func evaluateFinishCall(
        arguments: [String: Any],
        activeGoal: GoalRecord?
    ) -> Result<FinishGoalCall, String> {
        guard let active = activeGoal, active.isActive else {
            return .failure("No active goal is currently running in this conversation.")
        }
        let rawStatus = (arguments["status"] as? String ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        let status: GoalStatus
        switch rawStatus {
        case "completed", "complete", "done", "succeeded", "success":
            status = .completed
        case "cancelled", "canceled", "cancel", "stopped", "stop", "aborted":
            status = .cancelled
        default:
            return .failure("Invalid finish_goal arguments: provide 'status' ('completed' or 'cancelled') and 'summary'.")
        }

        let summary = (arguments["summary"] as? String ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !summary.isEmpty else {
            return .failure("finish_goal requires a non-empty 'summary' explaining the verified outcome or cancellation reason.")
        }

        let evidence = extractEvidence(from: arguments["evidence"])
        if status == .completed && evidence.isEmpty {
            return .failure("Evidence required before completing a goal: provide non-empty 'evidence' mapping every deliverable in the original objective to concrete observed outputs (file paths, test results, build logs, or command output). Re-verify and call finish_goal again.")
        }

        return .success(FinishGoalCall(status: status, summary: summary, evidence: evidence))
    }

    private static func extractEvidence(from raw: Any?) -> [String] {
        if let arr = raw as? [String] {
            return arr.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        }
        if let arr = raw as? [Any] {
            return arr.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty }
        }
        if let str = raw as? String {
            let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix("["),
               let data = trimmed.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data) as? [Any] {
                return parsed.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }
                    .filter { !$0.isEmpty }
            }
            if !trimmed.isEmpty {
                return trimmed
                    .split(whereSeparator: \.isNewline)
                    .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                    .filter { !$0.isEmpty }
            }
        }
        return []
    }
}
