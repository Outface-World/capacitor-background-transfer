import XCTest
@testable import BackgroundTransferCore

/// Every request of a `wifiOnly` transfer refuses cellular and expensive networks; every request of
/// any other transfer allows both.
final class RequestsTests: XCTestCase {
    let m = UploadOptionsCheck.mib
    lazy var size = 11 * m

    func record(_ proto: String?, wifiOnly: Bool?, list: Bool = true) -> TransferRecord {
        var r = TransferRecord(id: "t1", direction: proto == nil ? .download : .upload, url: "http://h/o?sv=1&sig=abc", path: "/f")
        r.protocol = proto
        r.wifiOnly = wifiOnly
        r.headers = ["X-A": "1"]
        if proto == "s3-multipart" {
            r.url = "http://s3/b/k?uploadId=x"
            r.partUrls = (1...3).map { "http://s3/b/k?partNumber=\($0)&uploadId=x" }
            r.partSize = 5 * m
            if list { r.listPartsUrl = "http://s3/b/k?uploadId=x&list" }
        }
        if proto == "azure-blocks" { r.blockSize = 5 * m }
        return r
    }

    /// Each request the plugin can make for `r`, named.
    func everyRequest(_ wifiOnly: Bool?) -> [(String, URLRequest?)] {
        let fb = record("firebase-resumable", wifiOnly: wifiOnly)
        let put = record("put", wifiOnly: wifiOnly)
        let s3 = record("s3-multipart", wifiOnly: wifiOnly)
        let az = record("azure-blocks", wifiOnly: wifiOnly)
        let dl = record(nil, wifiOnly: wifiOnly)
        return [
            ("session query and session check", Requests.sessionQuery(fb)),
            ("the whole file", Requests.finalize(fb, offset: 0)),
            ("a remainder", Requests.finalize(fb, offset: 100)),
            ("put", PartsUpload.putRequest(put)),
            ("ListParts", PartsUpload.probe(s3)),
            ("Get Block List", PartsUpload.probe(az)),
            ("an S3 part", PartsUpload.partRequest(s3, n: 2, size: size)),
            ("an Azure block", PartsUpload.partRequest(az, n: 2, size: size)),
            ("the S3 commit", PartsUpload.commitRequest(s3, size: size)?.0),
            ("the Azure commit", PartsUpload.commitRequest(az, size: size)?.0),
            ("a download", Requests.download(dl, from: 0)),
            ("a download's remainder", Requests.download(dl, from: 100))
        ]
    }

    func testEveryRequestOfAWifiOnlyTransferRefusesCellularAndExpensiveNetworks() {
        for (name, request) in everyRequest(true) {
            guard let request = request else { return XCTFail("\(name): no request") }
            XCTAssertFalse(request.allowsCellularAccess, name)
            XCTAssertFalse(request.allowsExpensiveNetworkAccess, name)
            XCTAssertTrue(request.allowsConstrainedNetworkAccess, "\(name): Low Data Mode is not considered")
        }
    }

    func testEveryRequestOfAnyOtherTransferAllowsBoth() {
        for wifiOnly in [nil, false] as [Bool?] {
            for (name, request) in everyRequest(wifiOnly) {
                guard let request = request else { return XCTFail("\(name): no request") }
                XCTAssertTrue(request.allowsCellularAccess, name)
                XCTAssertTrue(request.allowsExpensiveNetworkAccess, name)
            }
        }
    }

    func testTheRequestsMadeHereKeepTheirShape() {
        let fb = record("firebase-resumable", wifiOnly: true)
        let query = Requests.sessionQuery(fb)
        XCTAssertEqual(query?.httpMethod, "POST")
        XCTAssertEqual(query?.value(forHTTPHeaderField: "X-Goog-Upload-Command"), "query")
        XCTAssertEqual(query?.value(forHTTPHeaderField: "X-A"), "1")
        XCTAssertEqual(query?.timeoutInterval, UploadOutcome.checkTimeout)
        let fin = Requests.finalize(fb, offset: 100)
        XCTAssertEqual(fin?.value(forHTTPHeaderField: "X-Goog-Upload-Command"), "upload, finalize")
        XCTAssertEqual(fin?.value(forHTTPHeaderField: "X-Goog-Upload-Offset"), "100")
        XCTAssertEqual(fin?.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")
        let dl = record(nil, wifiOnly: true)
        XCTAssertNil(Requests.download(dl, from: 0)?.value(forHTTPHeaderField: "Range"))
        XCTAssertEqual(Requests.download(dl, from: 100)?.value(forHTTPHeaderField: "Range"), "bytes=100-")
        XCTAssertEqual(Requests.download(dl, from: 0)?.value(forHTTPHeaderField: "Accept-Encoding"), "identity")
    }

    func testResumeDataIsUsedOnlyWithTheWifiOnlyItWasMadeWith() {
        let on = record(nil, wifiOnly: true)
        let off = record(nil, wifiOnly: nil)
        XCTAssertTrue(Requests.resumesFromResumeData(previous: on, now: on))
        XCTAssertTrue(Requests.resumesFromResumeData(previous: off, now: off))
        XCTAssertTrue(Requests.resumesFromResumeData(previous: off, now: record(nil, wifiOnly: false)))
        XCTAssertFalse(Requests.resumesFromResumeData(previous: off, now: on))
        XCTAssertFalse(Requests.resumesFromResumeData(previous: on, now: off))
        XCTAssertTrue(Requests.resumesFromResumeData(previous: nil, now: off), "no earlier record: an earlier version's, made without a limit")
    }

    func testTheRecordShowsWifiOnlyOnlyWhenSet() {
        XCTAssertEqual(record(nil, wifiOnly: true).js["wifiOnly"] as? Bool, true)
        XCTAssertNil(record(nil, wifiOnly: false).js["wifiOnly"])
        XCTAssertNil(record(nil, wifiOnly: nil).js["wifiOnly"])
    }

    func testARecordStoredByAnEarlierVersionIsNotWifiOnly() throws {
        // What an earlier version stored: the same fields, no wifiOnly.
        let old = try JSONEncoder().encode(record(nil, wifiOnly: nil))
        XCTAssertFalse(String(decoding: old, as: UTF8.self).contains("wifiOnly"))
        let r = try JSONDecoder().decode(TransferRecord.self, from: old)
        XCTAssertNil(r.wifiOnly)
        XCTAssertTrue(Requests.download(r, from: 0)?.allowsCellularAccess == true)
    }

    func testWifiOnlyIsStoredWithTheRecord() throws {
        let data = try JSONEncoder().encode(record(nil, wifiOnly: true))
        XCTAssertEqual(try JSONDecoder().decode(TransferRecord.self, from: data).wifiOnly, true)
    }

    func testTheOptionIsCheckedWithTheWrappersWords() {
        XCTAssertNil(TransferPaths.checkWifiOnly(nil))
        XCTAssertNil(TransferPaths.checkWifiOnly(NSNumber(value: true)))
        XCTAssertNil(TransferPaths.checkWifiOnly(kCFBooleanFalse as NSNumber))
        for bad: Any in [NSNumber(value: 1), NSNumber(value: 0), "yes", NSNull(), [String: Any]()] {
            XCTAssertEqual(TransferPaths.checkWifiOnly(bad), "wifiOnly must be true or false", "\(bad)")
        }
    }
}
