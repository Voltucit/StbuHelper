import Foundation

@MainActor
enum AppUpdates {
    static let releasePage = URL(string: "https://github.com/Voltucit/StbuHelper/releases/latest")!
    private static let api = URL(string: "https://api.github.com/repos/Voltucit/StbuHelper/releases/latest")!
    private static let lastAttemptKey = "appUpdates.lastAttempt"

    private struct Release: Decodable {
        let tag_name: String
        let draft: Bool
        let prerelease: Bool
    }

    static func checkIfDue(settings: UserDefaults) async throws -> Object {
        let now = Date().timeIntervalSince1970
        let last = settings.double(forKey: lastAttemptKey)
        guard last <= 0 || now < last || now - last >= 24 * 60 * 60 else { return Object() }
        settings.set(now, forKey: lastAttemptKey)

        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForRequest = 5
        config.timeoutIntervalForResource = 10
        let session = URLSession(configuration: config, delegate: NoRedirects(), delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        var request = URLRequest(url: api)
        request.setValue("StbuHelper", forHTTPHeaderField: "User-Agent")
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        let (data, response) = try await session.data(for: request)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { return Object() }
        let release = try JSONDecoder().decode(Release.self, from: data)
        guard !release.draft, !release.prerelease, (1...48).contains(release.tag_name.utf8.count) else { return Object() }
        return ["tag": release.tag_name]
    }
}
