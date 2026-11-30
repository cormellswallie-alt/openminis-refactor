import SwiftUI

// MARK: - 1. Pinned Collapsible Live Task Checklist Banner (Antigravity update_steps)

struct NextStepChecklistBanner: View {
    let sessionKey: String
    @ObservedObject private var store = NextSessionStateStore.shared
    @State private var isExpanded = false

    var body: some View {
        if let state = store.checklist(for: sessionKey), !state.steps.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        isExpanded.toggle()
                    }
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: state.failedCount > 0 ? "exclamationmark.circle.fill" : "checklist")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(state.failedCount > 0 ? .red : .accentColor)

                        VStack(alignment: .leading, spacing: 2) {
                            Text(state.headlineText)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            ProgressView(value: state.progressFraction)
                                .tint(state.failedCount > 0 ? .red : .accentColor)
                        }

                        Text("\(state.doneCount)/\(state.totalCount)")
                            .font(.caption2.monospacedDigit().weight(.semibold))
                            .foregroundStyle(.secondary)

                        Image(systemName: isExpanded ? "chevron.up" : "chevron.down")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.secondary)
                    }
                }
                .buttonStyle(.plain)

                if isExpanded {
                    Divider()
                    VStack(alignment: .leading, spacing: 5) {
                        ForEach(Array(state.steps.enumerated()), id: \.element.id) { idx, step in
                            HStack(alignment: .top, spacing: 7) {
                                Image(systemName: step.status.sfSymbolName)
                                    .font(.system(size: 12))
                                    .foregroundStyle(color(for: step.status))
                                    .padding(.top, 1)
                                Text("\(idx + 1). \(step.title)")
                                    .font(.caption)
                                    .foregroundStyle(step.status == .done || step.status == .skipped ? .secondary : .primary)
                                    .strikethrough(step.status == .skipped, color: .secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                                Spacer(minLength: 0)
                            }
                        }
                        HStack {
                            Spacer()
                            Button {
                                withAnimation {
                                    isExpanded = false
                                    store.clearChecklist(for: sessionKey)
                                }
                            } label: {
                                Label("Clear", systemImage: "xmark.circle")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            .buttonStyle(.plain)
                        }
                        .padding(.top, 2)
                    }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background {
                RoundedRectangle(cornerRadius: 14, style: .continuous).fill(.regularMaterial)
                RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Color.accentColor.opacity(0.06))
            }
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(Color.accentColor.opacity(0.24), lineWidth: 0.75)
            )
            .shadow(color: .black.opacity(0.06), radius: 8, x: 0, y: 2)
            .padding(.horizontal, 12)
            .padding(.top, 6)
            .padding(.bottom, 2)
        }
    }

    private func color(for status: ChecklistStepStatus) -> Color {
        switch status {
        case .pending: return .secondary
        case .inProgress: return .blue
        case .done: return .green
        case .skipped: return .orange
        case .failed: return .red
        }
    }
}

// MARK: - 2. Plan Mode Pill & Opt-In Mid-Loop Steering Bar

struct NextComposerControlStrip: View {
    @ObservedObject var vm: AIChatViewModel
    @ObservedObject private var store = NextSessionStateStore.shared
    @State private var steeringDraft: String = ""
    @State private var showGoalHistory = false
    @State private var dismissedGoalId: String?

    private var sessionKey: String { vm.nextSessionKey }
    private var mode: AgentExecutionMode { store.mode(for: sessionKey) }
    private var isSteeringExpanded: Bool { store.isSteeringExpanded(for: sessionKey) }
    private var pendingSteers: [ToolResultSteeringNote] { store.pendingSteeringNotes(for: sessionKey) }
    private var activeGoal: GoalRecord? { store.activeGoal(for: sessionKey) }
    private var goalHistory: [GoalRecord] { store.goalHistory(for: sessionKey) }

    private var isChinese: Bool {
        let lang = AppBundle.current.preferredLocalizations.first ?? Locale.preferredLanguages.first ?? "en"
        return lang.lowercased().hasPrefix("zh")
    }

    var body: some View {
        VStack(spacing: 6) {
            if let latestGoal = activeGoal ?? goalHistory.last,
               latestGoal.isActive || dismissedGoalId != latestGoal.id {
                NextActiveGoalBanner(
                    goal: latestGoal,
                    hasHistory: !goalHistory.isEmpty,
                    isChinese: isChinese,
                    onTapHistory: { showGoalHistory = true },
                    onCancelOrDismiss: {
                        withAnimation(.easeInOut(duration: 0.18)) {
                            if latestGoal.isActive {
                                _ = store.cancelActiveGoal(sessionKey: sessionKey)
                                UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                                vm.transientNotice = isChinese ? "当前目标已取消" : "Active goal cancelled"
                            } else {
                                dismissedGoalId = latestGoal.id
                            }
                        }
                    }
                )
            }

            HStack(spacing: 8) {
                // Plan Mode toggle pill
                Button {
                    withAnimation(.easeInOut(duration: 0.18)) {
                        let next = store.togglePlanMode(for: sessionKey)
                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        vm.transientNotice = next == .plan
                            ? (isChinese ? "已开启规划模式（只读，禁止改写文件）" : "Plan Mode active (read-only)")
                            : (isChinese ? "已切回常规模式（可读写）" : "Normal Mode restored")
                    }
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: mode == .plan ? "map.fill" : "map")
                            .font(.system(size: 11, weight: .semibold))
                        Text(mode == .plan
                             ? (isChinese ? "规划模式 · 只读" : "Plan · Read-Only")
                             : (isChinese ? "规划模式" : "Plan"))
                            .font(.system(size: 11, weight: .medium))
                    }
                    .foregroundStyle(mode == .plan ? Color.orange : Color.secondary)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 4)
                    .background(
                        Capsule().fill(mode == .plan ? Color.orange.opacity(0.16) : Color(UIColor.secondarySystemBackground).opacity(0.85))
                    )
                    .overlay(
                        Capsule().strokeBorder(mode == .plan ? Color.orange.opacity(0.45) : Color.secondary.opacity(0.2), lineWidth: 0.75)
                    )
                }
                .buttonStyle(.plain)

                // Opt-in Steering button (only shown when agent is actively running)
                if vm.isProcessing {
                    Button {
                        withAnimation(.easeInOut(duration: 0.18)) {
                            store.setSteeringExpanded(!isSteeringExpanded, for: sessionKey)
                        }
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "steeringwheel")
                                .font(.system(size: 11, weight: .semibold))
                            Text(isChinese ? "主动纠偏" : "Steer")
                                .font(.system(size: 11, weight: .medium))
                            if !pendingSteers.isEmpty {
                                Text("\(pendingSteers.count)")
                                    .font(.system(size: 10, weight: .bold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(Capsule().fill(Color.accentColor))
                            }
                        }
                        .foregroundStyle(isSteeringExpanded ? Color.accentColor : Color.primary)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(
                            Capsule().fill(isSteeringExpanded ? Color.accentColor.opacity(0.16) : Color(UIColor.secondarySystemBackground).opacity(0.85))
                        )
                        .overlay(
                            Capsule().strokeBorder(isSteeringExpanded ? Color.accentColor.opacity(0.5) : Color.secondary.opacity(0.2), lineWidth: 0.75)
                        )
                    }
                    .buttonStyle(.plain)
                }

                Spacer()
            }
            .padding(.horizontal, 14)

            // Opt-in steering input panel (user must explicitly open it)
            if vm.isProcessing && isSteeringExpanded {
                VStack(alignment: .leading, spacing: 6) {
                    if !pendingSteers.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 6) {
                                ForEach(pendingSteers) { note in
                                    HStack(spacing: 4) {
                                        Text(note.text)
                                            .font(.caption2)
                                            .lineLimit(1)
                                        Button {
                                            store.removeSteering(sessionKey: sessionKey, noteId: note.id)
                                        } label: {
                                            Image(systemName: "xmark.circle.fill")
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(Capsule().fill(Color.accentColor.opacity(0.12)))
                                }
                            }
                        }
                    }

                    HStack(spacing: 8) {
                        TextField(
                            isChinese ? "输入纠偏指令（下个工具结果自动注入）…" : "Send course correction for next tool turn…",
                            text: $steeringDraft
                        )
                        .font(.subheadline)
                        .textFieldStyle(.plain)
                        .submitLabel(.send)
                        .onSubmit { submitSteering() }

                        Button {
                            submitSteering()
                        } label: {
                            Image(systemName: "arrow.up.circle.fill")
                                .font(.system(size: 22))
                                .foregroundStyle(steeringDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? Color.secondary.opacity(0.4) : Color.accentColor)
                        }
                        .disabled(steeringDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(Color(UIColor.secondarySystemBackground))
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .strokeBorder(Color.accentColor.opacity(0.35), lineWidth: 0.75)
                )
                .padding(.horizontal, 14)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .padding(.bottom, 2)
        .sheet(isPresented: $showGoalHistory) {
            NextGoalHistorySheet(
                goals: goalHistory,
                isChinese: isChinese,
                onCancelActive: {
                    _ = store.cancelActiveGoal(sessionKey: sessionKey)
                    vm.transientNotice = isChinese ? "当前目标已取消" : "Active goal cancelled"
                }
            )
        }
    }

    private func submitSteering() {
        let trimmed = steeringDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        if store.enqueueSteering(sessionKey: sessionKey, text: trimmed) != nil {
            steeringDraft = ""
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            vm.transientNotice = isChinese ? "已加入纠偏队列，将在下一工具结果生效" : "Steering queued for next tool result"
        }
    }
}

// MARK: - 3. Autonomous Goal Mode Banner & History Sheet (Antigravity /goal)

struct NextActiveGoalBanner: View {
    let goal: GoalRecord
    let hasHistory: Bool
    let isChinese: Bool
    let onTapHistory: () -> Void
    let onCancelOrDismiss: () -> Void

    private var accentColor: Color {
        switch goal.status {
        case .active: return .accentColor
        case .completed: return .green
        case .cancelled: return .secondary
        }
    }

    private var statusTitle: String {
        switch goal.status {
        case .active: return isChinese ? "目标运行中" : "Active Goal"
        case .completed: return isChinese ? "目标已完成" : "Goal Completed"
        case .cancelled: return isChinese ? "目标已取消" : "Goal Cancelled"
        }
    }

    var body: some View {
        TimelineView(.periodic(from: .now, by: goal.isActive ? 1.0 : 60.0)) { context in
            let elapsed = GoalModeEngine.formatDuration(seconds: goal.elapsedSeconds(now: context.date))
            let contSuffix = goal.continuationCount > 0 ? " · #\(goal.continuationCount)" : ""

            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Image(systemName: goal.status == .completed ? "checkmark.circle.fill" : "flag.fill")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(accentColor)

                    Text("\(statusTitle) · \(elapsed)\(contSuffix)")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.primary)
                        .lineLimit(1)

                    Spacer(minLength: 4)

                    if hasHistory {
                        Button(action: onTapHistory) {
                            Image(systemName: "clock.arrow.circlepath")
                                .font(.system(size: 12, weight: .medium))
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                    }

                    Button(action: onCancelOrDismiss) {
                        Image(systemName: "xmark.circle.fill")
                            .font(.system(size: 14))
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }

                Text(goal.objective)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 7)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(accentColor.opacity(goal.isActive ? 0.14 : 0.09))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(accentColor.opacity(goal.isActive ? 0.42 : 0.22), lineWidth: 0.75)
            )
            .contentShape(Rectangle())
            .onTapGesture { onTapHistory() }
            .padding(.horizontal, 14)
        }
    }
}

struct NextGoalHistorySheet: View {
    let goals: [GoalRecord]
    let isChinese: Bool
    let onCancelActive: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if goals.isEmpty {
                    Text(isChinese
                         ? "当前会话还没有目标记录。输入 /goal <目标与验收标准> 即可启动自主目标模式。"
                         : "No goals in this conversation yet. Type /goal <objective> to start an autonomous goal.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(goals.reversed()) { goal in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack(spacing: 8) {
                                Text(badgeLabel(for: goal.status))
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(badgeColor(for: goal.status))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 2)
                                    .background(Capsule().fill(badgeColor(for: goal.status).opacity(0.15)))

                                Text(GoalModeEngine.formatDuration(seconds: goal.elapsedSeconds()))
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(.secondary)

                                if goal.continuationCount > 0 {
                                    Text(isChinese ? "自检 \(goal.continuationCount) 次" : "\(goal.continuationCount) audit(s)")
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                            }

                            Text(goal.objective)
                                .font(.subheadline.weight(.medium))

                            if let summary = goal.summary, !summary.isEmpty {
                                Text(summary)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }

                            if !goal.evidence.isEmpty {
                                VStack(alignment: .leading, spacing: 3) {
                                    ForEach(Array(goal.evidence.enumerated()), id: \.offset) { _, item in
                                        Label(item, systemImage: "checkmark.seal.fill")
                                            .font(.caption2)
                                            .foregroundStyle(.green)
                                    }
                                }
                                .padding(.top, 2)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .navigationTitle(isChinese ? "会话目标记录" : "Conversation Goals")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if goals.contains(where: { $0.isActive }) {
                    ToolbarItem(placement: .topBarLeading) {
                        Button(isChinese ? "取消目标" : "Cancel Goal", role: .destructive) {
                            onCancelActive()
                        }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(isChinese ? "完成" : "Done") { dismiss() }
                }
            }
        }
    }

    private func badgeLabel(for status: GoalStatus) -> String {
        switch status {
        case .active: return isChinese ? "进行中" : "Active"
        case .completed: return isChinese ? "已完成" : "Completed"
        case .cancelled: return isChinese ? "已取消" : "Cancelled"
        }
    }

    private func badgeColor(for status: GoalStatus) -> Color {
        switch status {
        case .active: return .accentColor
        case .completed: return .green
        case .cancelled: return .red
        }
    }
}
