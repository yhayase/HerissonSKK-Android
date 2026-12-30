#!/usr/bin/env python3
"""署名済み HerissonSKK APK と配布記録を照合します。"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile


APP_ID = "se.haya.skk"
BUILD_TOOLS_VERSION = "35.0.0"
REPORT_DIRECTORY = Path("build/reports/local-verification")
NS = "{http://schemas.android.com/apk/res/android}"
TOOLS_NS = "{http://schemas.android.com/tools}"
COMPONENTS = {"activity", "activity-alias", "service", "provider", "receiver", "instrumentation"}
REQUESTED_PERMISSIONS = {"uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m"}
VERSION = r"[0-9]+\.[0-9]+\.[0-9]+"
COMMIT_ID = r"[0-9a-f]{40}(?:[0-9a-f]{24})?"
SHA256 = r"[0-9a-f]{64}"
SIGNATURE_ENTRY = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)", re.I)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*arguments):
    return subprocess.check_output(arguments, encoding="utf-8", stderr=subprocess.STDOUT)


def git(root, *arguments):
    return run("git", "-C", root, *arguments)


def digest_stream(stream):
    result = hashlib.sha256()
    while block := stream.read(1024 * 1024):
        result.update(block)
    return result.hexdigest()


def digest(path):
    with path.open("rb") as stream:
        return digest_stream(stream)


def read_local_result(result_path):
    result_path = result_path.resolve()
    require(result_path.parent.parent.parts[-3:] == REPORT_DIRECTORY.parts,
            f"{REPORT_DIRECTORY}/<実行ID>/result.json を指定してください")
    root = result_path.parents[4]
    result = json.loads(result_path.read_text(encoding="utf-8"))
    commit = result.get("commit", "")
    require(result.get("success") is True and result.get("dirty") is False,
            "ローカル検証が成功していないか、検証時に未コミットの変更がありました")
    require(re.fullmatch(COMMIT_ID, commit)
            and git(root, "rev-parse", "--verify", f"{commit}^{{commit}}").strip() == commit,
            "ローカル検証のコミットを確認できません")
    release_artifacts = [artifact for artifact in result.get("artifacts", []) if artifact.get("variant") == "release"]
    require(len(release_artifacts) == 1, "ローカル検証の release APK を一意に特定できません")
    artifact = release_artifacts[0]
    relative = Path(artifact["path"])
    unsigned = (root / relative).resolve()
    require(not relative.is_absolute() and unsigned.is_relative_to(root) and unsigned.suffix == ".apk",
            "ローカル検証の APK パスがビルド作業ツリー内の相対パスではありません")
    unsigned_hash = digest(unsigned)
    require(unsigned_hash == artifact["sha256"] and unsigned.stat().st_size == artifact["bytes"],
            "署名前の APK がローカル検証の記録と一致しません")
    return root, commit, unsigned, unsigned_hash


def release_configuration(root, commit):
    gradle = git(root, "show", f"{commit}:app/build.gradle.kts")
    values = {}
    for key, pattern in {
        "applicationId": r'"([^"\n]+)"',
        "versionName": rf'"({VERSION})"',
        "versionCode": r"([0-9]+)",
        "minSdk": r"([0-9]+)",
        "targetSdk": r"([0-9]+)",
    }.items():
        matches = re.findall(rf"^[ \t]*{key}[ \t]*=[ \t]*{pattern}[ \t]*(?://[^\n]*)?$", gradle, re.M)
        require(len(matches) == 1, f"検証対象の Gradle 設定で {key} を一意に取得できません")
        values[key] = matches[0]
    require(values["applicationId"] == APP_ID, f"アプリ ID は {APP_ID} を指定してください")
    return values["versionName"], int(values["versionCode"]), int(values["minSdk"]), int(values["targetSdk"])


def compare_target(root, commit, ref, record_path, prepare):
    target = git(root, "rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}").strip()
    if prepare:
        require(target == commit, "--prepare ではリリース対象とローカル検証のコミットを一致させてください")
        return target
    changed = set(git(root, "diff", "--name-only", "--no-renames", "-z", commit, target, "--").split("\0")) - {""}
    unexpected = changed - {record_path}
    if unexpected:
        paths = ", ".join(sorted(unexpected)[:10])
        raise ValueError(f"リリース対象には検証対象と異なるファイルが {len(unexpected)} 件あります。{paths}")
    return target


def record_text(root, target, path):
    require(git(root, "ls-tree", "--name-only", target, "--", path).strip(),
            f"リリース対象に {path} がありません")
    return git(root, "show", f"{target}:{path}")


def check_record_build_commit(record, commit):
    fields = re.findall(r"^[ \t]*\|[ \t]*ビルド対象[ \t]*(?=\||$)(.*)$", record, re.M)
    require(len(fields) == 1, "配布記録に「ビルド対象」の行を一つ記載してください")
    recorded = re.fullmatch(rf"\|[ \t]*`({COMMIT_ID})`[ \t]*(?:（[^|`]*）[ \t]*)?\|[ \t]*", fields[0])
    require(recorded, "配布記録の「ビルド対象」に完全なコミット ID を記載してください")
    require(recorded[1] == commit, "配布記録の「ビルド対象」がローカル検証のコミットと一致しません")


def record_values(record, labels, pattern):
    matches = []
    for line in record.splitlines():
        if not line.startswith("|"):
            continue
        columns = line.split("|")
        if len(columns) == 4 and columns[1].strip() in labels:
            matches.extend(re.findall(pattern, columns[2]))
    require(len(matches) == 1, f"配布記録から項目を一意に取得できません。{', '.join(labels)}")
    return matches[0]


def check_record(record, version, code, apk_hash, fingerprint):
    recorded_version, recorded_code = record_values(record, ("versionName / versionCode",),
                                                    rf"`({VERSION})`\s*/\s*`([0-9]+)`")
    require((recorded_version, int(recorded_code)) == (version, code), "APK の版番号が配布記録と一致しません")
    recorded_hash = record_values(record, ("APK SHA-256", "署名済み APK"), rf"`({SHA256})`")
    require(recorded_hash == apk_hash, "APK の SHA-256 が配布記録と一致しません")
    recorded_fingerprint = record_values(record, ("開発署名の証明書 SHA-256", "署名方式・署名証明書 SHA-256"),
                                         rf"`({SHA256})`")
    require(recorded_fingerprint == fingerprint, "APK の署名証明書が配布記録と一致しません")


def find_build_tools(root, explicit):
    if explicit is None:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        properties = root / "local.properties"
        if not sdk and properties.is_file():
            sdk = next((line.removeprefix("sdk.dir=").strip() for line in properties.read_text().splitlines()
                        if line.startswith("sdk.dir=")), None)
        require(sdk, "Android SDK の場所か --build-tools を指定してください")
        sdk_path = Path(sdk).expanduser()
        explicit = root / sdk_path / "build-tools" / BUILD_TOOLS_VERSION
    directory = explicit.resolve()
    properties = directory / "source.properties"
    require(properties.is_file() and f"Pkg.Revision={BUILD_TOOLS_VERSION}" in properties.read_text().splitlines(),
            f"{directory} の Build Tools {BUILD_TOOLS_VERSION} を確認できません")
    for name in ("aapt", "apksigner", "zipalign"):
        require(os.access(directory / name, os.X_OK) and (directory / name).is_file(), f"{directory / name} を実行できません")
    return directory


def signer(build_tools, apk):
    report = run(build_tools / "apksigner", "verify", "--verbose", "--print-certs", apk)
    for scheme in ("v2", "v3"):
        require(re.search(rf"^Verified using {scheme} scheme \(.+\): true$", report, re.M),
                f"{apk.name} の {scheme} 署名を確認できません")
    require("Number of signers: 1" in report.splitlines(), f"{apk.name} の署名者が一人ではありません")
    fingerprint = re.search(rf"^Signer #1 certificate SHA-256 digest: ({SHA256})$", report, re.M)
    require(fingerprint, f"{apk.name} の署名証明書の SHA-256 指紋を取得できません")
    return fingerprint[1]


def package_version(badging):
    match = re.search(rf"^package: name='{re.escape(APP_ID)}' versionCode='([0-9]+)' "
                      rf"versionName='({VERSION})'(?: |$)", badging, re.M)
    require(match, f"APK のパッケージが {APP_ID} でないか、版番号を取得できません")
    return match[2], int(match[1])


def fqcn(name, package=APP_ID):
    if name.startswith("."):
        return package + name
    return name if "." in name else f"{package}.{name}"


def manifest_source(root, commit):
    release_components, other_components = set(), set()
    requested, declared = set(), set()
    files = git(root, "ls-tree", "-r", "--name-only", "-z", commit, "--", "app/src", "test-editor/src").split("\0")
    require("app/src/main/AndroidManifest.xml" in files, "アプリの main マニフェストがありません")
    for path in files:
        if not re.fullmatch(r"(?:app|test-editor)/src/[^/]+/AndroidManifest\.xml", path):
            continue
        source = ET.fromstring(git(root, "show", f"{commit}:{path}"))
        default_package = "se.haya.skk.testeditor" if path.startswith("test-editor/") else APP_ID
        package = source.get("package", default_package)
        components = {(node.tag, fqcn(node.attrib[NS + "name"], package)) for node in source.iter()
                      if node.tag in COMPONENTS and node.get(TOOLS_NS + "node") not in {"remove", "removeAll"}}
        if path.split("/")[:3] in (["app", "src", "main"], ["app", "src", "release"]):
            release_components.update(components)
            requested.update(node.attrib[NS + "name"] for node in source if node.tag in REQUESTED_PERMISSIONS)
            declared.update(node.attrib[NS + "name"] for node in source if node.tag == "permission")
        else:
            other_components.update(components)
    return release_components, other_components - release_components, requested, declared


def inspect_manifest(manifest, permissions, source):
    expected, excluded, expected_requested, expected_declared = source
    require(not re.search(r"^ *A: android:(?:debuggable|testOnly)(?:\(|=)", manifest, re.M),
            "マニフェストに debuggable または testOnly 属性があります")
    nodes = re.findall(r"^ *E: (\S+)[^\n]*((?:\n *A: [^\n]*)*)", manifest, re.M)
    require(any(tag == "application" for tag, _ in nodes), "APK の application 要素がありません")
    packaged, requested, declared = set(), set(), set()
    for tag, attributes in nodes:
        if tag not in COMPONENTS | REQUESTED_PERMISSIONS | {"permission"}:
            continue
        name = re.search(r'A: android:name(?:\([^)]*\))?="([^"]+)"', attributes)
        require(name, f"APK の {tag} の名前を取得できません")
        if tag in COMPONENTS:
            packaged.add((tag, fqcn(name[1])))
        elif tag in REQUESTED_PERMISSIONS:
            requested.add(name[1])
        else:
            declared.add(name[1])
    forbidden = {(tag, name) for tag, name in packaged
                 if tag == "instrumentation" or name.startswith("androidx.test.")} | (packaged & excluded)
    require(not forbidden, f"配布用マニフェストに試験用コンポーネントがあります。{sorted(forbidden)}")
    unexpected = {(tag, name) for tag, name in packaged - expected if name.startswith(APP_ID + ".")}
    require(expected <= packaged and not unexpected,
            f"アプリのコンポーネントが配布用マニフェストと一致しません。追加={sorted(unexpected)} 欠落={sorted(expected - packaged)}")
    dumped_requested = set(re.findall(r"^uses-permission(?:-sdk-(?:23|m))?: name='([^']+)'", permissions, re.M))
    dumped_declared = set(re.findall(r"^permission: (\S+)$", permissions, re.M))
    require("android.permission.INTERNET" in requested, "ネットワーク辞書に必要な INTERNET 権限がありません")
    require(requested == dumped_requested and declared == dumped_declared
            and expected_requested <= requested and expected_declared <= declared,
            "APK の権限一覧が配布用マニフェストと一致しません")
    # アプリの配布用ソース外からマージされた項目を、リリース時に確認できるよう記録します。
    return {
        "permissions": sorted(requested),
        "declared_permissions": sorted(declared),
        "components": sorted(packaged),
        "merged_permissions": sorted(requested - expected_requested),
        "merged_declared_permissions": sorted(declared - expected_declared),
        "merged_components": sorted(packaged - expected),
    }


def zip_contents(apk):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), f"{apk.name} の ZIP エントリが重複しています")
        result = {}
        # 全エントリを読み切る際に CRC を検査し、展開後の内容を SHA-256 で照合します。
        for name in names:
            with archive.open(name) as stream:
                result[name] = digest_stream(stream)
        return result


def compare_zip_contents(unsigned, signed):
    unsigned_entries, signed_entries = zip_contents(unsigned), zip_contents(signed)
    added = signed_entries.keys() - unsigned_entries.keys()
    require(all(SIGNATURE_ENTRY.fullmatch(name) for name in added),
            f"署名時に署名ファイル以外が追加されました。{sorted(added)}")
    require(unsigned_entries == {name: value for name, value in signed_entries.items() if name not in added},
            "署名前後で既存の ZIP エントリの内容が変化しました")
    return len(unsigned_entries), len(signed_entries), sorted(added)


def write_atomically(path, text):
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            stream.write(text)
            stream.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def write_checksums(apk, apk_hash):
    path = apk.with_name("SHA256SUMS")
    expected = f"{apk_hash}  {apk.name}\n"
    require(digest(apk) == apk_hash, "検証中に署名済み APK の SHA-256 が変化しました")
    if not path.exists():
        write_atomically(path, expected)
    require(path.read_bytes() == expected.encode("utf-8"), "SHA256SUMS と署名済み APK の照合に失敗しました")


def verify(args):
    root, commit, unsigned, unsigned_hash = read_local_result(args.result)
    version, code, min_sdk, target_sdk = release_configuration(root, commit)
    path = f"docs/releases/{version}.md"
    target = compare_target(root, commit, args.target, path, args.prepare)
    candidate_record = None if args.prepare else record_text(root, target, path)
    if candidate_record is not None:
        check_record_build_commit(candidate_record, commit)
    build_tools = find_build_tools(root, args.build_tools)
    signed = args.output_dir.resolve() / f"HerissonSKK-{version}.apk"
    previous = args.previous_apk.resolve()
    aapt = build_tools / "aapt"

    previous_version, previous_code = package_version(run(aapt, "dump", "badging", previous))
    require(tuple(map(int, version.split("."))) > tuple(map(int, previous_version.split("."))) and code > previous_code,
            "versionName と versionCode はいずれも前版より大きくしてください")
    previous_record = (args.previous_record.read_text(encoding="utf-8") if args.previous_record else
                       record_text(root, target, f"docs/releases/{previous_version}.md"))
    previous_hash, previous_fingerprint = digest(previous), signer(build_tools, previous)
    check_record(previous_record, previous_version, previous_code, previous_hash, previous_fingerprint)

    apk_hash, fingerprint = digest(signed), signer(build_tools, signed)
    require(fingerprint == previous_fingerprint, "前版 APK と署名証明書が一致しません")
    if candidate_record is not None:
        check_record(candidate_record, version, code, apk_hash, fingerprint)
    run(build_tools / "zipalign", "-c", "-P", "16", "4", signed)
    badging = run(aapt, "dump", "badging", signed)
    require(package_version(badging) == (version, code), "APK の版番号が Gradle 設定と一致しません")
    require({f"sdkVersion:'{min_sdk}'", f"targetSdkVersion:'{target_sdk}'"}.issubset(badging.splitlines()),
            "APK の SDK が Gradle 設定と一致しません")
    require("application-debuggable" not in badging.splitlines(), "APK がデバッグ可能です")
    permissions = run(aapt, "dump", "permissions", signed)
    manifest = run(aapt, "dump", "xmltree", signed, "AndroidManifest.xml")
    manifest_details = inspect_manifest(manifest, permissions, manifest_source(root, commit))
    unsigned_count, signed_count, added = compare_zip_contents(unsigned, signed)

    record = {
        "verified_source_commit": commit,
        "release_target_commit": target,
        "release_record_checked": not args.prepare,
        "local_verification": args.result.resolve().relative_to(root).as_posix(),
        "signed_bytes": signed.stat().st_size,
        "signed_sha256": apk_hash,
        "unsigned_bytes": unsigned.stat().st_size,
        "unsigned_sha256": unsigned_hash,
        "signer_sha256": fingerprint,
        "previous_version_name": previous_version,
        "previous_version_code": previous_code,
        "previous_signed_sha256": previous_hash,
        "previous_signer_sha256": previous_fingerprint,
        "package": APP_ID,
        "version_name": version,
        "version_code": code,
        "min_sdk": min_sdk,
        "target_sdk": target_sdk,
        **manifest_details,
        "unsigned_zip_entries": unsigned_count,
        "signed_zip_entries": signed_count,
        "added_signature_entries": added,
    }
    write_checksums(signed, apk_hash)
    write_atomically(signed.with_name("verification.json"), json.dumps(record, ensure_ascii=False, indent=2) + "\n")
    print(f"署名済み APK の検証が成功しました。{signed}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--result", required=True, type=Path, help="ビルド作業ツリーのローカル検証結果 result.json")
    parser.add_argument("--previous-apk", required=True, type=Path, help="直近の公開 APK")
    parser.add_argument("--previous-record", type=Path, help="直近の公開記録の Markdown ファイル")
    parser.add_argument("--target", required=True, help="リリース対象のコミットまたは Git 参照")
    parser.add_argument("--prepare", action="store_true", help="配布記録を作成する前にローカル検証のコミットで APK を照合します")
    parser.add_argument("--output-dir", required=True, type=Path, help="署名済み APK があるディレクトリ")
    parser.add_argument("--build-tools", type=Path, help="Android Build Tools 35.0.0 のディレクトリ")
    args = parser.parse_args()
    try:
        verify(args)
    except subprocess.CalledProcessError as error:
        # 署名検査が失敗した場合も証明書の詳細を標準エラーへ出力しません。
        parser.exit(1, f"検証に失敗しました。{Path(error.cmd[0]).name} が終了コード {error.returncode} を返しました\n")
    except (OSError, ValueError, TypeError, AttributeError, KeyError, ET.ParseError, zipfile.BadZipFile) as error:
        parser.exit(1, f"検証に失敗しました。{error}\n")


if __name__ == "__main__":
    main()
