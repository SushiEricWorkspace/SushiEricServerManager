"""正式版DataModel 0.5.0 / CombatCore 0.3.0でManagerのPG接続を検証する。"""
import argparse
import ctypes
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import time

VERSION = "0.5.0"
CORE_VERSION = "0.3.0"
DATAMODEL_COMMIT = "e519fa64e062302e44813175c261852b0aaae55a"
CORE_COMMIT = "9cbb7aaba545722d01fd5adae8d8eb2a50fa5f65"
GROUP = "io.github.sushiericworkspace"
HASHES = {
    "sushieric-datamodel": {
        "jar": "3415a31c5f1f419c9b4520ba0dc7ed72d290f818a263c26407585c9cbc22860b",
        "pom": "98be993ed9ce727f28113a5797bc7738d4249b8f230a200347491bc8df053049"
    },
    "sushieric-datamodel-host-adapter": {
        "runtime.zip": "0cc74e41a509a7ce0dbe775e381929e541b6159d6c9b247a635581faa4099067",
        "pom": "41e5738983e0015ec139a7c0f9530ce54930a03246c942cc3f5a83181151b593"
    },
    "sushieric-combat-core": {
        "jar": "0fd15aa22caf19aab6af75cdde41031fd7c075d4a498dbec555c450315e118e7",
        "pom": "aacbd21918a4dff540bb1093386e2011b375e1a05430a2d01ba54176bbd5a7f4",
        "module": "87938bb54b1f23010ac0c61c9885ddc810578cca821eb2af6f1c1a325010007c"
    }
}


def resources():
    class Memory(ctypes.Structure):
        _fields_ = [("length", ctypes.c_ulong), ("load", ctypes.c_ulong)] + [
            (name, ctypes.c_ulonglong) for name in
            ("total", "available", "total_page", "available_page", "total_virtual", "available_virtual", "extended")]
    memory = Memory()
    memory.length = ctypes.sizeof(memory)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory)):
        raise OSError("空きRAMを確認できません")
    return memory.available, shutil.disk_usage("C:/").free

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, required=True)
    parser.add_argument("--core-repository", type=Path, required=True)
    parser.add_argument("--work-root", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--host-java-home", type=Path)
    parser.add_argument("--tests", action="append", default=[])
    parser.add_argument("tasks", nargs="+")
    args = parser.parse_args()
    task_names = {task.rsplit(":", 1)[-1] for task in args.tasks}
    if not task_names <= {"build", "test", "compileKotlin", "compileTestKotlin",
                          "compilePostgresPortTestKotlin", "postgresPortTest",
                          "verifyPostgresPortInputs", "verifyReleaseContents"}:
        parser.error("検証taskの完全名を指定してください。起動・包装・releaseはこのrunnerの対象外です")
    pg = "postgresPortTest" in task_names
    if pg and (args.host_java_home is None or not args.host_java_home.is_absolute()):
        parser.error("PG試験には固定Host用JDKの絶対pathも指定してください")
    if os.name != "nt" or not all(p.is_absolute() for p in
            (args.repository, args.core_repository, args.work_root, args.java_home)):
        parser.error("今回の検証はWindowsと明示した絶対pathを必要とします")
    for module, extensions in HASHES.items():
        repository, version = (args.core_repository, CORE_VERSION) if module == "sushieric-combat-core" else (args.repository, VERSION)
        for extension, expected in extensions.items():
            suffix = "-runtime.zip" if extension == "runtime.zip" else "." + extension
            path = repository / GROUP.replace(".", "/") / module / version / (module + "-" + version + suffix)
            if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
                raise ValueError("正式版artifactのhash不一致: " + path.name)
    until = time.monotonic() + 6 * 60 * 60
    while True:
        ram, disk = resources()
        print(f"resource-gate RAMBytes={ram} CFreeBytes={disk}", flush=True)
        if ram >= (24 if pg else 16) * 1024**3 and disk >= 100 * 1024**3:
            break
        if time.monotonic() >= until:
            raise RuntimeError("resource-waitの上限に到達しました")
        time.sleep(30)
    work = args.work_root
    work.mkdir(parents=True, exist_ok=True)
    temp = work / "tmp"
    temp.mkdir(exist_ok=True)
    env = os.environ.copy()
    env.update(JAVA_HOME=str(args.java_home), TEMP=str(temp), TMP=str(temp),
               GRADLE_USER_HOME=str(work / "gradle-home"))
    # 共有依存キャッシュはGradleの読取専用機能で使い、task側に不足分だけ保存する。
    cache = Path.home() / ".gradle/caches/modules-2"
    if cache.is_dir():
        env["GRADLE_RO_DEP_CACHE"] = str(cache.parent)
    distribution = Path.home() / ".gradle/wrapper/dists/gradle-9.5.0-bin"
    target = work / "gradle-home/wrapper/dists/gradle-9.5.0-bin"
    if distribution.is_dir() and not target.exists():
        shutil.copytree(distribution, target)
    init = work / "validation.init.gradle"
    init.write_text("""
allprojects {
    tasks.withType(Test).configureEach {
        def base = new File(System.getenv('TEMP'), project.name + '-' + name)
        systemProperty 'glass.platform', 'headless'
        systemProperty 'prism.order', 'sw'
        systemProperty 'postgresPortHeadlessValidation', 'true'
        systemProperty 'java.io.tmpdir', base.absolutePath
        systemProperty 'sushieric.test.configRoot', new File(base, 'config').absolutePath
        systemProperty 'user.home', new File(base, 'home').absolutePath
        doFirst { base.mkdirs(); new File(base, 'home').mkdirs() }
    }
}
""", encoding="utf-8")
    command = [str(Path(__file__).resolve().parent.parent / "gradlew.bat"), *args.tasks,
        "--no-daemon", "--console=plain", "--max-workers=2",
        "--project-cache-dir", str(work / "project-cache"), "-I", str(init),
        "-Dorg.gradle.jvmargs=-Xmx6g -Dfile.encoding=UTF-8 -Djava.io.tmpdir=" + str(temp).replace("\\", "/"),
        "-Pkotlin.compiler.execution.strategy=in-process", "-PpostgresPortValidation=true",
        "-PpostgresPortWorkRoot=" + str(work),
        "-PpostgresPortHostJavaHome=" + str(args.host_java_home or args.java_home),
        "-PdataModelReleaseVersion=" + VERSION,
        "-PdataModelReleaseRepository=" + str(args.repository),
        "-PcombatCoreReleaseRepository=" + str(args.core_repository),
        "-PcombatCoreReleaseVersion=" + CORE_VERSION,
        "-PdataModelSourceCommit=" + DATAMODEL_COMMIT,
        "-PcombatCoreSourceCommit=" + CORE_COMMIT,
        "-PcombatCoreDataModelCoordinate=" + GROUP + ":sushieric-datamodel:" + VERSION,
        "-PpostgresPortEditorSha256=" + HASHES["sushieric-datamodel"]["jar"],
        "-PpostgresPortHostSha256=" + HASHES["sushieric-datamodel-host-adapter"]["runtime.zip"],
        "-PpostgresPortCoreSha256=" + HASHES["sushieric-combat-core"]["jar"]]
    for pattern in args.tests:
        command.extend(["--tests", pattern])
    import msvcrt
    with (work / ".build.lock").open("a+b") as lock:
        lock.write(b"0"); lock.flush(); lock.seek(0)
        msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        try:
            result = subprocess.run(command, env=env, cwd=Path(__file__).resolve().parent.parent)
        finally:
            lock.seek(0); msvcrt.locking(lock.fileno(), msvcrt.LK_UNLCK, 1)
    raise SystemExit(result.returncode)

if __name__ == "__main__":
    main()
