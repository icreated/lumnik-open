#!/usr/bin/env python3
"""Every CompletableFuture async call names its executor (#2610).

A CompletableFuture's default async executor is the JVM's to pick, and JDK 25 picks differently from JDK 21: where the
common pool's parallelism is 1 (a 2-vCPU host: the GitHub runner, a small hub), JDK 21 ran each task on a thread of its
own, JDK 25 runs it on the common pool's one worker. A task that blocks there, on a database lock or a socket, keeps
every later one from starting. Seven race ITs starved that way on the first nightly on JDK 25, green on every laptop.

So, in every module's Java sources, each call of a method in REQUIRED passes the arguments it names there, the
executor last. Arguments are counted at the call's top level: a comma inside parentheses, brackets, braces, a string or
a comment does not count. One inside a generic type's angle brackets does (Map<K, V> in an expression lambda): it can
let a call through, never fail a good one. A method reference (CompletableFuture::supplyAsync, or
CompletableFuture::<String>supplyAsync) names no executor whatever it is assigned to, so it fails.

Run:  scripts/check-async-executor.py
      scripts/check-async-executor.py --selftest
Exit 0 = clean, 1 = violations found, 2 = the check itself could not run.
"""
import argparse
import re
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

# The arguments each call passes with its executor: one stage's, or two stages' (delayedExecutor: a delay and its unit).
REQUIRED = dict.fromkeys(["supplyAsync", "runAsync", "completeAsync", "thenApplyAsync", "thenAcceptAsync",
                          "thenRunAsync", "thenComposeAsync", "whenCompleteAsync", "handleAsync", "exceptionallyAsync",
                          "exceptionallyComposeAsync"], 2) \
    | dict.fromkeys(["delayedExecutor", "thenCombineAsync", "thenAcceptBothAsync", "runAfterBothAsync",
                     "applyToEitherAsync", "acceptEitherAsync", "runAfterEitherAsync"], 3)
NAMES = "|".join(REQUIRED)
NAMED = re.compile(r"\b(?:" + NAMES + r")\b")
CALL = re.compile(r"\b(" + NAMES + r")\s*\(")
# A reference may name its type arguments, nested ones included: CompletableFuture::<List<String>>supplyAsync.
REFERENCE = re.compile(r"::\s*(?:<[^:;(){}]*?>\s*)?(" + NAMES + r")\b")
# A text block first, then strings and chars with their escapes, then comments: left to right, the first one wins, so
# "dir/*.java" opens no comment and "http://" is no comment.
LITERAL_OR_COMMENT = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'|//[^\n]*|/\*[\s\S]*?\*/')


def code(source: str) -> str:
    """The source with its comments and literals blanked, every offset and line kept."""
    return LITERAL_OR_COMMENT.sub(lambda m: re.sub(r"[^\n]", " ", m.group()), source)


def arguments(src: str, opening: int) -> int:
    """How many top-level arguments the call whose "(" is at {@code opening} passes (an empty call counts one)."""
    depth, commas = 0, 0
    for k in range(opening, len(src)):
        c = src[k]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
            if depth == 0:
                break
        elif c == "," and depth == 1:
            commas += 1
    return commas + 1


def check(root: Path) -> list[str]:
    problems = []
    for f in sorted(root.glob("*/src/*/java/**/*.java")):
        raw = f.read_text(errors="replace")
        if not NAMED.search(raw):   # blanking only removes text: a name absent before is absent after
            continue
        src = code(raw)
        bare = [m for m in CALL.finditer(src) if arguments(src, m.end() - 1) < REQUIRED[m.group(1)]]
        for m in sorted(bare + list(REFERENCE.finditer(src)), key=lambda m: m.start()):
            line = src.count("\n", 0, m.start()) + 1
            problems.append(f"{f.relative_to(root)}:{line}: {m.group(1)} names no executor, so it runs on the common "
                            f"pool, one worker on a 2-vCPU host (JDK 25, #2610). Pass one: in a hub test "
                            f"TestThreads.OWN, in another module's test a thread of its own (Thread::startVirtualThread),"
                            f" in production an executor its class owns.")
    return problems


def main(argv) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args(argv)
    if args.selftest:
        return selftest()
    try:
        problems = check(args.root)
    except OSError as e:
        print(f"check-async-executor: could not read the sources: {e}", file=sys.stderr)
        return 2
    for p in problems:
        print(p)
    print(f"{len(problems)} problem(s)" if problems else "Every async call names its executor.")
    return 1 if problems else 0


def selftest() -> int:
    """Each form must bite on its line when it names no executor, and stay quiet when it does, or when only prose names
    it. The body starts on line 3 of the file."""
    cases = [
        ("supplyAsync, no executor", "CompletableFuture.supplyAsync(() -> x);", [3]),
        ("supplyAsync, an executor", "CompletableFuture.supplyAsync(() -> x, exec);", []),
        ("runAsync, a block lambda whose commas are its own", "CompletableFuture.runAsync(() -> { f(a, b); });", [3]),
        ("runAsync over two lines, a delayed executor with a base", "CompletableFuture.runAsync(() -> close(b),\n"
         "    CompletableFuture.delayedExecutor(10, TimeUnit.MILLISECONDS, exec));", []),
        ("delayedExecutor, no base executor, on the second line", "CompletableFuture.runAsync(r,\n"
         "    CompletableFuture.delayedExecutor(10, TimeUnit.MILLISECONDS));", [4]),
        ("a one-stage form, no executor", "f.thenApplyAsync(v -> g(v, 1));", [3]),
        ("a two-stage form, no executor", "f.thenCombineAsync(o, (a, b) -> a + b);", [3]),
        ("a two-stage form, an executor", "f.thenCombineAsync(o, (a, b) -> a + b, exec);", []),
        ("prose and strings", "/** supplyAsync(task) runs on the common pool */\n// runAsync(r)\n"
         "String s = \"supplyAsync(x)\"; String t = \"\"\"\n  runAsync(y)\n  \"\"\";", []),
        ("a method reference", "Function<Supplier<X>, CompletableFuture<X>> f = CompletableFuture::supplyAsync;", [3]),
        ("a method reference with type arguments", "f = CompletableFuture::<String>supplyAsync;\n"
         "g = CompletableFuture:: <List<String>> supplyAsync;", [3, 4]),
        ("a call with type arguments, no executor", "CompletableFuture.<String>supplyAsync(() -> x);", [3]),
        ("a call with type arguments, an executor", "CompletableFuture.<String>supplyAsync(() -> x, exec);", []),
    ]
    failures = 0
    for name, body, lines in cases:
        with tempfile.TemporaryDirectory() as tmp:
            f = Path(tmp) / "m/src/test/java/p/A.java"
            f.parent.mkdir(parents=True)
            f.write_text("class A {\n  void a() {\n" + body + "\n  }\n}\n")
            found = [int(p.split(":")[1]) for p in check(Path(tmp))]
        if found != lines:
            failures += 1
            print(f"selftest FAILED: {name}: expected problems on lines {lines}, got {found}", file=sys.stderr)
    if failures:
        return 1
    print(f"selftest: {len(cases)} cases, each form bites on its line without an executor and spares prose")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
