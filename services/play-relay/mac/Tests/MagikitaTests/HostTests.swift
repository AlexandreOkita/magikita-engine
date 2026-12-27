import XCTest
@testable import Magikita

final class HostTests: XCTestCase {
    func testLinesOfTheEngineChangeThePanel() {
        var host = HostStatus()
        XCTAssertFalse(host.read("Forge development bridge listening on port 8080"))
        XCTAssertTrue(host.read(#"@host {"state":"confirm","code":"K7QM","page":"http://localhost:3000/play/computer?pair=1"}"#))
        XCTAssertEqual(host.code, "K7QM"); XCTAssertEqual(host.page?.query(), "pair=1")
        XCTAssertTrue(host.read(#"@host {"state":"ready"}"#))
        XCTAssertNil(host.code, "A code is gone once it was used")
        XCTAssertTrue(host.read(#"@host {"game":{"players":4,"turn":3}}"#))
        XCTAssertEqual(host.state, .ready); XCTAssertEqual(host.game, Game(players: 4, turn: 3))
        XCTAssertTrue(host.read(#"@host {"state":"something newer"}"#), "A state this app does not know changes nothing")
        XCTAssertEqual(host.state, .ready)
        XCTAssertFalse(host.read("@host not json"))
    }
    func testLinesArriveInPieces() {
        let splitter = LineSplitter()
        XCTAssertEqual(splitter.add(Data("@host {\"sta".utf8)), [])
        XCTAssertEqual(splitter.add(Data("te\":\"ready\"}\nnext".utf8)), [#"@host {"state":"ready"}"#])
        XCTAssertEqual(splitter.add(Data("\n\n".utf8)), ["next", ""])
    }
    func testTheSiteSaysWhichVersionsAreTooOld() {
        let release = Release(latest: "0.10.0", minimum: "0.2.1", page: "/play/computer")
        XCTAssertTrue(release.refuses("0.2.0")); XCTAssertTrue(release.refuses("0.1.9"))
        XCTAssertFalse(release.refuses("0.2.1")); XCTAssertFalse(release.refuses("0.10.0"), "Numbers, not letters"); XCTAssertFalse(release.refuses("1.0.0"))
        XCTAssertFalse(release.refuses("dev")); XCTAssertFalse(Release(latest: "", minimum: "soon", page: "").refuses("0.1.0"))
    }
    func testDownloadsOnlyFromTheSite() {
        let site = URL(string: "https://site.test")!
        func address(_ page: String) -> String { Release(latest: "", minimum: "", page: page).address(on: site).absoluteString }
        XCTAssertEqual(address("/play/download?for=mac"), "https://site.test/play/download?for=mac")
        for page in ["https://elsewhere.test/x", "//elsewhere.test/x", "file:///x", "http://site.test/x"] { XCTAssertEqual(address(page), "https://site.test/play/computer", page) }
    }
    func testEveryStateButTheFirstOffersAWayOn() {
        for state in HostState.allCases {
            var host = HostStatus(); host.state = state
            XCTAssertEqual(Words(host).action == nil, state == .starting, state.rawValue)
        }
    }
}
