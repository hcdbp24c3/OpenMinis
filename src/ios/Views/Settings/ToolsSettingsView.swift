import SwiftUI
import UserNotifications

// [merge v1.16] AgentToolSwitch now lives in Agent/Chat/AgentToolSwitch.swift
// (upstream moved it; migration in AgentToolSwitchMigration.swift). The fork's
// extra cases (webSearch/webFetch/repo/ask, defaults ON, governing() entries
// for WebSearchTool/WebFetchTool/RepoDigestTool/AskUserQuestion) must be added
// THERE — Swift enum cases cannot be added by extension from this file.

struct ToolsSettingsView: View {
    @AppStorage(AgentToolSwitch.browser.key) private var browserEnabled: Bool = AgentToolSwitch.browser.defaultValue
    @AppStorage(AgentToolSwitch.webSearch.key) private var webSearchEnabled: Bool = AgentToolSwitch.webSearch.defaultValue
    @AppStorage(AgentToolSwitch.webFetch.key) private var webFetchEnabled: Bool = AgentToolSwitch.webFetch.defaultValue
    @AppStorage(AgentToolSwitch.repo.key) private var repoEnabled: Bool = AgentToolSwitch.repo.defaultValue
    @AppStorage(AgentToolSwitch.ask.key) private var askEnabled: Bool = AgentToolSwitch.ask.defaultValue
    // [T-user-ask]
    @AppStorage(UserAskSettings.enabledKey) private var userAskEnabled: Bool = UserAskSettings.defaultEnabled
    @AppStorage(UserAskSettings.timeoutMinutesKey) private var userAskTimeout: Int = UserAskSettings.defaultTimeoutMinutes
    @AppStorage(UserAskSettings.notifyInBackgroundKey) private var userAskNotify: Bool = UserAskSettings.defaultNotifyInBackground
    @AppStorage(AgentToolSwitch.directModeKey) private var directModeEnabled: Bool = false
    @State private var notificationsDenied = false

    var body: some View {
        Form {
            Section {
                toolRow(AppLocalized("Browser Use"), tool: "browser_use", icon: "globe", isOn: $browserEnabled)
            } footer: {
                Text(AppLocalized("Browse the web in the in-app browser: open pages, read them, click and type. Stable and on by default. When off, the tool is removed from every conversation — the model does not see it at all."))
            }
            // [T-ios-web-search] Same kind of choice as Browser Use — may the
            // agent reach the network on its own — with a different cost: one
            // request instead of a WebView page load.
            Section {
                toolRow(AppLocalized("Web Search"), tool: WebSearchTool.name, icon: "magnifyingglass", isOn: $webSearchEnabled)
                NavigationLink {
                    WebSearchSettingsView()
                } label: {
                    Label(AppLocalized("Search engine"), systemImage: "gearshape")
                }
            } footer: {
                Text(AppLocalized("Search the web and get titles, URLs and snippets in one request — usually far faster than opening a page with the browser tool. Pick the engine and add API keys on the Search engine screen. Off removes the tool from every conversation."))
            }
            // [T-ios-web-fetch] The one-URL reader: headers, POST bodies, and an
            // optional real-browser render for pages that need JavaScript.
            Section {
                toolRow(AppLocalized("Web Fetch"), tool: WebFetchTool.name, icon: "arrow.down.doc", isOn: $webFetchEnabled)
            } footer: {
                Text(AppLocalized("Fetch one URL and read it as text, markdown, raw HTML or pretty JSON — with custom headers, POST bodies, and an optional JavaScript render. Cheaper than driving the browser and safer than curling from the terminal (private and metadata hosts are blocked)."))
            }
            // [T-ios-repo-digest] One call reads a whole repository, instead of a
            // clone or a page-by-page browse.
            Section {
                toolRow(AppLocalized("Repository digest"), tool: RepoDigestTool.name, icon: "chevron.left.forwardslash.chevron.right", isOn: $repoEnabled)
                // [T-git-vault] Credentials live in the vault, keyed by host, and are
                // shared with `git` in the terminal. The old "Repository digest"
                // settings page is gone: it only explained the auth scheme and linked
                // here, so a tap that just bounces to another screen was one page too
                // many. The tool itself and its switch above are unchanged.
                NavigationLink {
                    GitVaultView()
                } label: {
                    Label(AppLocalized("Git vault"), systemImage: "key.horizontal")
                }
            } footer: {
                Text(AppLocalized("Read a GitHub repository as a digest — file tree plus the contents that matter — in one call. Binary, vendored, minified and lock files are skipped; include/exclude globs narrow it further."))
            }
            // [T-ios-ask-user] The one tool that hands control back to the user.
            Section {
                toolRow(AppLocalized("Ask user"), tool: AskUserQuestion.name, icon: "questionmark.circle", isOn: $askEnabled)
            } footer: {
                Text(AppLocalized("Let the agent ask you a structured multiple-choice question when a choice is genuinely ambiguous, instead of guessing. The run pauses until you answer or skip."))
            }
            Section {
                Toggle(AppLocalized("Direct execution mode"), isOn: $directModeEnabled)
            } footer: {
                Text(AppLocalized("Execution-first persona: the agent completes legitimate tasks on your device directly, without refusal boilerplate. An authorized-context retry is attempted once if a provider declines a request. This does not change provider-side content policies."))
            }
            userAskSections
            // [T-sub-agents-v1] No Agents section here, and deliberately not
            // even a read-only pointer row: the switch belongs to the Sub Agents
            // page, next to the definitions it governs.
        }
        .navigationTitle(AppLocalized("Agent Tools"))
        .navigationBarTitleDisplayMode(.inline)
        .task {
            let status = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
            notificationsDenied = status == .denied
        }
    }

    // MARK: - [T-user-ask] User interaction

    @ViewBuilder
    private var userAskSections: some View {
        Section {
            toolRow(AppLocalized("User Interaction"), tool: "user_ask", icon: "questionmark.bubble", isOn: $userAskEnabled)
            if userAskEnabled {
                // [T-tools-subrow-indent] Sub-settings of the tool: their labels
                // line up with the tool's title, past the icon column. The
                // indent is on the label, so the value / switch stays at the
                // trailing edge and the row separator follows the label in.
                Picker(selection: $userAskTimeout) {
                    ForEach(UserAskSettings.timeoutChoices, id: \.self) { m in
                        Text(m == 0 ? AppLocalized("Indefinitely") : AppLocalized("\(m) min")).tag(m)
                    }
                } label: {
                    Text(AppLocalized("Wait for an answer")).padding(.leading, Self.subRowIndent)
                }
                Toggle(isOn: $userAskNotify) {
                    Text(AppLocalized("Notify when in the background")).padding(.leading, Self.subRowIndent)
                }
            }
        } footer: {
            VStack(alignment: .leading, spacing: 4) {
                Text(AppLocalized("Lets the assistant ask you to choose between options, or to confirm a risky action before doing it, on a card in the chat. Only in chats you are in — never for sub agents, Shortcuts or scheduled tasks. When off, the assistant decides for itself and does not take risky actions without your go-ahead."))
                if userAskEnabled && userAskNotify && notificationsDenied {
                    Text(AppLocalized("Notifications are off for Minis in iOS Settings — questions will only show when you open the app."))
                        .foregroundStyle(.orange)
                }
            }
        }
    }

    /// toolRow's icon column (22) plus its spacing (10): where its title starts.
    static let toolIconColumn: CGFloat = 22
    static let toolIconSpacing: CGFloat = 10
    static let subRowIndent: CGFloat = toolIconColumn + toolIconSpacing

    func toolRow(_ title: String, tool: String, icon: String, iconSize: CGFloat = 14,
                 accent: Color = Color.accentColor, isOn: Binding<Bool>) -> some View {
        Toggle(isOn: isOn) {
            HStack(spacing: Self.toolIconSpacing) {
                Image(systemName: icon)
                    .font(.system(size: iconSize))
                    .foregroundStyle(isOn.wrappedValue ? accent : Color.secondary)
                    .frame(width: Self.toolIconColumn)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                    Text(tool).font(.caption.monospaced()).foregroundStyle(.secondary)
                }
            }
        }
    }
}
