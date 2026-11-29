"""正式版DataModel 0.4.0 / CombatCore 0.2.0でManagerのPG接続を検証する。"""
import argparse
import ctypes
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import time

VERSION = "0.4.0"
CORE_VERSION = "0.2.0"
DATAMODEL_COMMIT = "aa0a3b7ed4221eae79c82acde15db536620548ca"
CORE_COMMIT = "9cbb7aaba545722d01fd5adae8d8eb2a50fa5f65"
GROUP = "io.github.sushiericworkspace"
HASHES = {
    "sushieric-datamodel": {
        "jar": "34bc692bce82cb9c8a0fcc53206ce6c0e90c03749eb7f56e315cbe0eb7495abb",
        "pom": "8986271cdb95ae0fe092384ebe7cde7e9ec3c7b6f98a332f8ea8f1b09774eb63"
    },
    "sushieric-datamodel-host-adapter": {
        "runtime.zip": "4bc9d3e7a11f0f8a3443778f900917a15a7924a5df3a8e521d4decbab6574986",
        "pom": "7e659661446a2badd5afe009650cc27f6a5fa8b04eec348bc78cf4feb48d0b66"
    },
    "sushieric-combat-core": {
        "jar": "0fd15aa22caf19aab6af75cdde41031fd7c075d4a498dbec555c450315e118e7",
        "pom": "550d5d648a4334cfc54a06888a1efd9e0e31bff88743c595df275828999b7d24",
        "module": "80ff4c221fdbb022e7d71a1225b302c71cfef0377d3c6a3b899946593a201b5c"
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
    return memory.available / 1024**3, shutil.disk_usage("C:/").free / 1024**3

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
        print(f"resource-gate RAM={ram:.6f}GiB C={disk:.6f}GiB", flush=True)
        if ram >= (24.0 if pg else 16.0) and disk >= 100.0:
            break
        if time.monotonic() >= until:
            raise RuntimeError("resource-waitの上限に到達しました")
        time.sleep(180)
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
