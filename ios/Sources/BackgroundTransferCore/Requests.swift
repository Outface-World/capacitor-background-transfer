import Foundation

/// Every request the plugin sends is made here (and in `PartsUpload`, through `make`), so each
/// carries its transfer's network limit: the background tasks and the plain requests alike.
public enum Requests {
    /// A `wifiOnly` transfer's request refuses cellular and expensive networks (a Personal Hotspot
    /// is expensive); every other request allows both, as a request does by default.
    public static func limit(_ request: inout URLRequest, wifiOnly: Bool) {
        request.allowsCellularAccess = !wifiOnly
        request.allowsExpensiveNetworkAccess = !wifiOnly
    }

    /// A request to `url` for `r`, with `r`'s network limit.
    public static func make(_ url: URL, for r: TransferRecord) -> URLRequest {
        var request = URLRequest(url: url)
        limit(&request, wifiOnly: r.wifiOnly == true)
        return request
    }

    /// `firebase-resumable`: `X-Goog-Upload-Command: query`, for a plain session. Its timeout fits
    /// inside the ~30 s a relaunched app gets, since the completion handler waits for this answer.
    public static func sessionQuery(_ r: TransferRecord) -> URLRequest? {
        guard let url = URL(string: r.url) else { return nil }
        var query = make(url, for: r)
        query.httpMethod = "POST"
        query.setValue("query", forHTTPHeaderField: "X-Goog-Upload-Command")
        for (k, v) in r.headers { query.setValue(v, forHTTPHeaderField: k) }
        query.httpBody = Data()
        query.timeoutInterval = UploadOutcome.checkTimeout
        return query
    }

    /// `firebase-resumable`: `upload, finalize` from `offset`, for the background session; its body
    /// is the whole file or the remainder copy.
    public static func finalize(_ r: TransferRecord, offset: Int64) -> URLRequest? {
        guard let url = URL(string: r.url) else { return nil }
        var request = make(url, for: r)
        request.httpMethod = "POST"
        for (k, v) in r.headers { request.setValue(v, forHTTPHeaderField: k) }
        request.setValue("upload, finalize", forHTTPHeaderField: "X-Goog-Upload-Command")
        request.setValue(String(offset), forHTTPHeaderField: "X-Goog-Upload-Offset")
        // A body sent without one goes as a form.
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        return request
    }

    /// A download from byte `have` (a `Range` when it is past 0), for the background session.
    public static func download(_ r: TransferRecord, from have: Int64) -> URLRequest? {
        guard let url = URL(string: r.url) else { return nil }
        var request = make(url, for: r)
        for (k, v) in r.headers { request.setValue(v, forHTTPHeaderField: k) }
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if have > 0 { request.setValue("bytes=\(have)-", forHTTPHeaderField: "Range") }
        return request
    }

    /// Whether a download started again may resume from the system's resume data. The resume data
    /// embeds the earlier attempt's request, network limit included, so it is used only when that
    /// attempt (`previous`) had the same `wifiOnly` as this start; otherwise the download starts
    /// afresh with a request of its own.
    public static func resumesFromResumeData(previous: TransferRecord?, now: TransferRecord) -> Bool {
        (previous?.wifiOnly == true) == (now.wifiOnly == true)
    }
}
