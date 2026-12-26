#!/usr/bin/env python3
"""Every server a test opens listens on the loopback address, never on every address (#2651).

On macOS a process listening on 127.0.0.1:P shadows a test server that took the same P on the wildcard: with
SO_REUSEADDR the kernel hands the wildcard bind a port already held on 127.0.0.1, and a request to localhost:P reaches
that process. OpenApiImporterTest got HTTP 400 that way in a release proof: 127.0.0.1:50462 was a kind cluster's API
server (deploy/helm/up.sh), whose TLS port answers plain HTTP with a 400. A loop on a developer's laptop measured about
one such answer in 1,500 requests (an IDE, the same kind cluster), and none in 4,000 once WireMock was bound to
127.0.0.1. Linux refuses that wildcard bind, so the hosted runners never see it: the laptop lanes do (release-lanes.sh,
the open edition's proof).

So, over every module's src/test/java, the three ways a test opens a server:

  1. a WireMockServer is built from TestServers.onLoopback() (the hub's testsupport), its address and port left as
     that sets them, never from a port or a configuration of its own;
  2. an InetSocketAddress is never built from a port alone (its one-argument constructor is the wildcard), nor on a
     null, "0.0.0.0" or "::" address, and nothing binds null — name InetAddress.getLoopbackAddress();
  3. a ServerSocket given a port is given the loopback address too (InetAddress.getLoopbackAddress() or "127.0.0.1");
     one built without arguments and bound later is the bind's business, under rule 2.

A port a test means to find closed comes from TestServers.closedPort(): picked without SO_REUSEADDR, it is not one
another process holds on the wildcard. Servers Docker publishes (Testcontainers, DevServices) are out of reach here;
the SFTP test container publishes its own on the loopback (SftpTestImage.container, #2585).

Comments are ignored, so a javadoc that explains the rule does not trip it.

Run:  scripts/check-test-servers-loopback.py
      scripts/check-test-servers-loopback.py --selftest
Exit 0 = clean, 1 = violations found, 2 = the check itself could not run.
"""

import re
import sys
import tempfile
from pathlib import Path

NAMES = ("WireMockServer", "InetSocketAddress", "ServerSocket", "bind(")
NEW = re.compile(r"\bnew\s+(?:[\w$]+\.)*(WireMockServer|InetSocketAddress|ServerSocket)\s*\(")
BIND_NULL = re.compile(r"\.bind\s*\(\s*null\b")
LOOPBACK = re.compile(r"getLoopbackAddress\s*\(\s*\)|\"127\.0\.0\.1\"")
WILDCARD = re.compile(r"^(?:\(\s*\w+\s*\)\s*)?null$|\"0\.0\.0\.0\"|\"::\"")
REBOUND = re.compile(r"\.(?:bindAddress|port)\s*\(")


def code(source: str) -> str:
    """The source without its comments, read token by token as check-test-profiles.py reads it: a string such as
    "dir/*.java" is not the start of a comment, and "http://" is not one either. A comment's newlines are kept, so a
    line counted in the result is the line in the file."""
    out, i, n = [], 0, len(source)
    while i < n:
        if source.startswith('"""', i):                       # text block
            end = source.find('"""', i + 3)
            end = n if end < 0 else end + 3
            out.append(source[i:end]); i = end
        elif source[i] in "\"'":                               # string or char literal, escapes honoured
            quote, j = source[i], i + 1
            while j < n and source[j] != quote and source[j] != "\n":
                j += 2 if source[j] == "\\" else 1
            out.append(source[i:j + 1]); i = j + 1
        elif source.startswith("//", i):
            end = source.find("\n", i)
            i = n if end < 0 else end
        elif source.startswith("/*", i):
            end = source.find("*/", i + 2)
            end = n if end < 0 else end + 2
            out.append(re.sub(r"[^\n]", " ", source[i:end])); i = end
        else:
            out.append(source[i]); i += 1
    return "".join(out)


def arguments(src: str, open_paren: int) -> list:
    """The top-level arguments of the call whose "(" is at open_paren, as written; a parenthesis or a comma inside a
    string or a char is text, not structure."""
    args, depth, start, j = [], 0, open_paren + 1, open_paren
    while j < len(src):
        c = src[j]
        if c in "\"'":
            quote, j = c, j + 1
            while j < len(src) and src[j] != quote and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
        elif c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
            if depth == 0:
                args.append(src[start:j])
                return [a.strip() for a in args] if any(a.strip() for a in args) else []
        elif c == "," and depth == 1:
            args.append(src[start:j]); start = j + 1
        j += 1
    return []


def refusal(name: str, args: list):
    if name == "WireMockServer":
        if not (args and args[0].startswith("TestServers.onLoopback()")) or REBOUND.search(args[0]):
            return "a WireMockServer not built from TestServers.onLoopback(), as it sets them, listens on every address"
    elif name == "InetSocketAddress":
        if len(args) == 1 or (args and WILDCARD.search(args[0])):
            return "an InetSocketAddress of a port alone (or a wildcard address) is every address: name InetAddress.getLoopbackAddress()"
    elif args and not any(LOOPBACK.search(a) for a in args):
        return "a ServerSocket given a port and no address listens on every address: pass InetAddress.getLoopbackAddress()"
    return None


def check(root: Path) -> list:
    problems = []
    for f in sorted(root.glob("*/src/test/java/**/*.java")):
        raw = f.read_text(errors="replace")
        if not any(name in raw for name in NAMES):
            continue  # stripping comments only removes text: a name absent before is absent after
        src = code(raw)
        for m in NEW.finditer(src):
            why = refusal(m.group(1), arguments(src, m.end() - 1))
            if why:
                problems.append(f"{f.relative_to(root)}:{src.count(chr(10), 0, m.start()) + 1}: {why}")
        for m in BIND_NULL.finditer(src):
            problems.append(f"{f.relative_to(root)}:{src.count(chr(10), 0, m.start()) + 1}: "
                            "a bind to null listens on every address: name InetAddress.getLoopbackAddress()")
    return problems


def main(args) -> int:
    if args == ["--selftest"]:
        return selftest()
    root = Path(__file__).resolve().parent.parent
    try:
        problems = check(root)
    except OSError as e:
        print(f"check-test-servers-loopback: could not read the tests: {e}", file=sys.stderr)
        return 2
    for p in problems:
        print(p)
    print(f"{len(problems)} problem(s)" if problems else "every test server listens on the loopback address.")
    return 1 if problems else 0


def selftest() -> int:
    """Each rule must bite on a tree built to break it, stay quiet on one that does not, and name the right line."""
    cases = [
        ("WireMock from the helper, https added", "wm = new WireMockServer(TestServers.onLoopback().dynamicHttpsPort());", False),
        ("WireMock on a port", "var wm = new WireMockServer(0);", True),
        ("WireMock on a configuration of its own", "wm = new WireMockServer(options().dynamicPort());", True),
        ("WireMock, its name qualified", "wm = new com.github.tomakehurst.wiremock.WireMockServer(0);", True),
        ("WireMock from the helper, rebound", "wm = new WireMockServer(TestServers.onLoopback().bindAddress(\"0.0.0.0\"));", True),
        ("WireMock from the helper, on a fixed port", "wm = new WireMockServer(TestServers.onLoopback().port(8080));", True),
        ("an HttpServer on a port alone", "HttpServer.create(new InetSocketAddress(0), 0);", True),
        ("an address of a port in a variable", "bind(new InetSocketAddress(port));", True),
        ("an address on 0.0.0.0", "bind(new InetSocketAddress(\"0.0.0.0\", 9000));", True),
        ("an address on ::", "bind(new InetSocketAddress(\"::\", 9000));", True),
        ("an address on null", "bind(new InetSocketAddress((InetAddress) null, 0));", True),
        ("a bind to null", "ServerSocketChannel.open().bind(null);", True),
        ("a host holding a parenthesis and a comma", "new InetSocketAddress(host(\"),\"), 0);", False),
        ("a port alone, a parenthesis in a later string", "new InetSocketAddress(port); String s = \"(\"; int a, b;", True),
        ("an HttpServer on the loopback", "HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);", False),
        ("a ServerSocket on a port alone", "try (var s = new ServerSocket(0)) {}", True),
        ("a ServerSocket on a port in a variable", "new java.net.ServerSocket(port);", True),
        ("a ServerSocket on a port, a backlog and no address", "new ServerSocket(0, 50, null);", True),
        ("a ServerSocket on the loopback", "new ServerSocket(0, 0, InetAddress.getLoopbackAddress());", False),
        ("a ServerSocket on 127.0.0.1", "new ServerSocket(0, 0, InetAddress.getByName(\"127.0.0.1\"));", False),
        ("a ServerSocket bound later", "ServerSocket s = new ServerSocket();", False),
        ("a comment naming the rule", "// never new WireMockServer(0)\n/* nor new ServerSocket(0) */ int x;", False),
    ]
    failures = 0
    for label, body, want_red in cases:
        red = bool(run_on("class T { void t() throws Exception {\n" + body + "\n} }"))
        failures += report(label, red == want_red, "red" if red else "green")
    # the line named is the line in the file, below a comment of several lines
    found = run_on("class T {\n  /**\n   * three\n   * lines\n   */\n  Object s = new ServerSocket(0);\n}")
    failures += report("the line below a javadoc", found[:1] == ["m/src/test/java/p/T.java:6"],
                       found[0] if found else "nothing")
    return 1 if failures else 0


def run_on(source: str) -> list:
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "m/src/test/java/p/T.java"
        path.parent.mkdir(parents=True)
        path.write_text(source)
        return [p.split(": ", 1)[0] for p in check(Path(tmp))]


def report(label: str, ok: bool, got: str) -> int:
    print(f"{'ok  ' if ok else 'FAIL'} {label}: {got}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
