#!/usr/bin/env python3
"""Release APK, merged manifest, and R8 preservation verifier for QingPing.

Uses only the Python 3 standard library.
Exit code 0 iff all checks pass; non-zero otherwise.
"""

from __future__ import annotations

import json
import struct
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

FORBIDDEN_PERMISSIONS = (
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.WAKE_LOCK",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.READ_EXTERNAL_STORAGE",
)

FORBIDDEN_DATATRANSPORT_COMPONENTS = (
    "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver",
)

REGISTRAR_VALUE = "com.google.firebase.components.ComponentRegistrar"
REGISTRAR_PREFIX = "com.google.firebase.components:"

REQUIRED_SHIZUKU_AND_SERVICE_CLASSES = (
    ("com.qingping.app.service.ShizukuGrantUserService", True),
    ("com.qingping.app.service.IShizukuGrantService", False),
    ("com.qingping.app.service.QingPingAccessibilityService", True),
)


def _read_uleb128(data: bytes, offset: int) -> Tuple[int, int]:
    result = 0
    shift = 0
    while True:
        byte = data[offset]
        offset += 1
        result |= (byte & 0x7F) << shift
        if (byte & 0x80) == 0:
            return result, offset
        shift += 7


class DexIndex:
    """Minimal pure-Python DEX parser extracting class_defs and defined method signatures."""

    def __init__(self) -> None:
        # Map JVM descriptor (e.g. "Lcom/example/Foo;") -> set of (method_name, short_proto)
        # where short_proto is e.g. "()V" or "(Ljava/lang/String;)I"
        self.class_methods: Dict[str, Set[Tuple[str, str]]] = {}
        self.all_strings: Set[str] = set()

    def load_dex(self, data: bytes) -> None:
        if len(data) < 0x70 or data[:4] != b"dex\n":
            raise ValueError("Invalid DEX header")

        (
            string_ids_size,
            string_ids_off,
            type_ids_size,
            type_ids_off,
            proto_ids_size,
            proto_ids_off,
            _field_ids_size,
            _field_ids_off,
            method_ids_size,
            method_ids_off,
            class_defs_size,
            class_defs_off,
        ) = struct.unpack_from("<12I", data, 0x38)

        strings: List[str] = []
        for i in range(string_ids_size):
            (str_data_off,) = struct.unpack_from("<I", data, string_ids_off + i * 4)
            _utf16_len, pos = _read_uleb128(data, str_data_off)
            end = data.index(0, pos)
            s = data[pos:end].decode("utf-8", errors="replace")
            strings.append(s)
        self.all_strings.update(strings)

        types: List[str] = []
        for i in range(type_ids_size):
            (desc_idx,) = struct.unpack_from("<I", data, type_ids_off + i * 4)
            types.append(strings[desc_idx])

        protos: List[str] = []
        for i in range(proto_ids_size):
            _shorty_idx, ret_type_idx, params_off = struct.unpack_from(
                "<3I", data, proto_ids_off + i * 12
            )
            param_descs: List[str] = []
            if params_off != 0:
                (param_count,) = struct.unpack_from("<I", data, params_off)
                for p in range(param_count):
                    (p_type_idx,) = struct.unpack_from("<H", data, params_off + 4 + p * 2)
                    param_descs.append(types[p_type_idx])
            protos.append(f"({''.join(param_descs)}){types[ret_type_idx]}")

        methods: List[Tuple[str, str]] = []
        for i in range(method_ids_size):
            _class_idx, proto_idx, name_idx = struct.unpack_from(
                "<HHI", data, method_ids_off + i * 8
            )
            methods.append((strings[name_idx], protos[proto_idx]))

        for i in range(class_defs_size):
            (
                class_idx,
                _access_flags,
                _superclass_idx,
                _interfaces_off,
                _source_file_idx,
                _annotations_off,
                class_data_off,
                _static_values_off,
            ) = struct.unpack_from("<8I", data, class_defs_off + i * 32)
            class_desc = types[class_idx]
            defined = self.class_methods.setdefault(class_desc, set())
            if class_data_off == 0:
                continue

            pos = class_data_off
            static_fields_size, pos = _read_uleb128(data, pos)
            instance_fields_size, pos = _read_uleb128(data, pos)
            direct_methods_size, pos = _read_uleb128(data, pos)
            virtual_methods_size, pos = _read_uleb128(data, pos)

            for _ in range(static_fields_size + instance_fields_size):
                _, pos = _read_uleb128(data, pos)  # field_idx_diff
                _, pos = _read_uleb128(data, pos)  # access_flags

            for count in (direct_methods_size, virtual_methods_size):
                method_idx = 0
                for _ in range(count):
                    diff, pos = _read_uleb128(data, pos)
                    _, pos = _read_uleb128(data, pos)  # access_flags
                    _, pos = _read_uleb128(data, pos)  # code_off
                    method_idx += diff
                    defined.add(methods[method_idx])

    @staticmethod
    def fqcn_to_desc(fqcn: str) -> str:
        return f"L{fqcn.replace('.', '/')};"

    def has_class(self, fqcn: str) -> bool:
        return self.fqcn_to_desc(fqcn) in self.class_methods

    def has_method(self, fqcn: str, method_name: str, proto: str) -> bool:
        desc = self.fqcn_to_desc(fqcn)
        return (method_name, proto) in self.class_methods.get(desc, set())


def find_merged_release_manifest(repo_root: Path) -> Path:
    base = repo_root / "app" / "build" / "intermediates" / "merged_manifests" / "release"
    preferred = base / "processReleaseManifest" / "AndroidManifest.xml"
    if preferred.is_file():
        return preferred
    candidates = sorted(base.rglob("AndroidManifest.xml")) if base.exists() else []
    if not candidates:
        raise FileNotFoundError(
            f"Merged release AndroidManifest.xml not found under {base}. "
            "Run ./gradlew :app:assembleRelease first."
        )
    return candidates[0]


def find_release_apk(repo_root: Path) -> Path:
    apk_dir = repo_root / "app" / "build" / "outputs" / "apk" / "release"
    for preferred_name in ("app-release.apk", "app-release-unsigned.apk"):
        candidate = apk_dir / preferred_name
        if candidate.is_file():
            return candidate
    candidates = sorted(apk_dir.glob("*.apk")) if apk_dir.exists() else []
    if not candidates:
        raise FileNotFoundError(
            f"Release APK not found under {apk_dir}. Run ./gradlew :app:assembleRelease first."
        )
    return candidates[0]


def parse_r8_mapping_identity(mapping_path: Path) -> Dict[str, str]:
    """Return {original_fqcn: obfuscated_fqcn} from R8 mapping.txt."""
    mapping: Dict[str, str] = {}
    if not mapping_path.is_file():
        return mapping
    with mapping_path.open("r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            if not line or line[0] in (" ", "\t", "#"):
                continue
            stripped = line.strip()
            if " -> " in stripped and stripped.endswith(":"):
                orig, obf = stripped[:-1].split(" -> ", 1)
                mapping[orig.strip()] = obf.strip()
    return mapping


def parse_r8_usage(usage_path: Path) -> Tuple[Set[str], Dict[str, Set[str]]]:
    """Return (stripped_classes, {class_fqcn: set_of_stripped_member_lines})."""
    stripped_classes: Set[str] = set()
    stripped_members: Dict[str, Set[str]] = {}
    if not usage_path.is_file():
        return stripped_classes, stripped_members

    current_class: Optional[str] = None
    with usage_path.open("r", encoding="utf-8", errors="replace") as fh:
        for raw_line in fh:
            line = raw_line.rstrip("\r\n")
            if not line:
                continue
            if not line[0].isspace():
                if line.endswith(":"):
                    current_class = line[:-1].strip()
                    stripped_members.setdefault(current_class, set())
                else:
                    current_class = None
                    stripped_classes.add(line.strip())
            elif current_class is not None:
                stripped_members.setdefault(current_class, set()).add(line.strip())
    return stripped_classes, stripped_members


def verify_class_survived_r8(
    fqcn: str,
    require_noarg_init: bool,
    dex_index: DexIndex,
    mapping: Dict[str, str],
    stripped_classes: Set[str],
    stripped_members: Dict[str, Set[str]],
) -> List[str]:
    errors: List[str] = []

    if fqcn in stripped_classes:
        errors.append(f"{fqcn}: listed as completely stripped in R8 usage.txt")

    if fqcn in mapping and mapping[fqcn] != fqcn:
        errors.append(f"{fqcn}: obfuscated in mapping.txt as {mapping[fqcn]}")

    if not dex_index.has_class(fqcn):
        errors.append(f"{fqcn}: class_def missing from release APK DEX")
    elif require_noarg_init and not dex_index.has_method(fqcn, "<init>", "()V"):
        errors.append(f"{fqcn}: no-arg constructor <init>()V missing from release APK DEX")

    if require_noarg_init:
        for member in stripped_members.get(fqcn, set()):
            if "<init>()" in member:
                errors.append(f"{fqcn}: no-arg constructor listed as stripped in usage.txt ({member})")

    return errors


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    failures: List[str] = []

    print("=== QingPing Release APK Verifier ===")

    try:
        manifest_path = find_merged_release_manifest(repo_root)
        apk_path = find_release_apk(repo_root)
    except FileNotFoundError as exc:
        print(f"[FAIL] {exc}")
        return 1

    mapping_dir = repo_root / "app" / "build" / "outputs" / "mapping" / "release"
    mapping_path = mapping_dir / "mapping.txt"
    usage_path = mapping_dir / "usage.txt"

    print(f"Manifest : {manifest_path.relative_to(repo_root)}")
    print(f"APK      : {apk_path.relative_to(repo_root)}")
    print(f"Mapping  : {mapping_path.relative_to(repo_root)} (exists={mapping_path.is_file()})")

    if not mapping_path.is_file():
        failures.append(f"R8 mapping.txt not found at {mapping_path}; is isMinifyEnabled=true enabled?")

    mapping = parse_r8_mapping_identity(mapping_path)
    stripped_classes, stripped_members = parse_r8_usage(usage_path)

    # Parse merged release manifest
    tree = ET.parse(manifest_path)
    root = tree.getroot()
    app_elem = root.find("application")
    if app_elem is None:
        print("[FAIL] <application> element missing from merged manifest")
        return 1

    # ------------------------------------------------------------------
    # Check 1: Manifest Privacy Gate
    # ------------------------------------------------------------------
    c1_errors: List[str] = []
    declared_permissions = {
        elem.get(f"{ANDROID_NS}name", "")
        for elem in root.findall("uses-permission")
    }
    declared_permissions |= {
        elem.get(f"{ANDROID_NS}name", "")
        for elem in root.findall("uses-permission-sdk-23")
    }

    for perm in FORBIDDEN_PERMISSIONS:
        if perm in declared_permissions:
            c1_errors.append(f"Forbidden permission present: {perm}")

    allow_backup = app_elem.get(f"{ANDROID_NS}allowBackup")
    if allow_backup != "false":
        c1_errors.append(f'android:allowBackup must be "false", found: {allow_backup!r}')

    component_names: Set[str] = set()
    for tag in ("service", "receiver", "activity", "provider"):
        for elem in app_elem.findall(tag):
            name = elem.get(f"{ANDROID_NS}name", "")
            if name:
                component_names.add(name)

    for forbidden_comp in FORBIDDEN_DATATRANSPORT_COMPONENTS:
        short_name = forbidden_comp.rsplit(".", 1)[-1]
        for present in component_names:
            if present == forbidden_comp or present.endswith(f".{short_name}") or present == short_name:
                c1_errors.append(f"Forbidden DataTransport telemetry component present: {present}")

    if c1_errors:
        print("[FAIL] Check 1 (Manifest Privacy Gate):")
        for err in c1_errors:
            print(f"  - {err}")
        failures.extend(c1_errors)
    else:
        print(
            "[PASS] Check 1 (Manifest Privacy Gate): "
            f"{len(declared_permissions)} permissions checked, 0 forbidden, "
            'allowBackup="false", 0 DataTransport telemetry components.'
        )

    # Load all classes*.dex from release APK for Checks 2 & 3
    dex_index = DexIndex()
    dex_count = 0
    apk_entries: List[str] = []
    with zipfile.ZipFile(apk_path, "r") as zf:
        apk_entries = zf.namelist()
        for entry in apk_entries:
            if entry.startswith("classes") and entry.endswith(".dex") and "/" not in entry:
                dex_index.load_dex(zf.read(entry))
                dex_count += 1

        skip_rules_bytes = zf.read("assets/skip_rules.json") if "assets/skip_rules.json" in apk_entries else None

    if dex_count == 0:
        failures.append("No classes*.dex found inside release APK")

    # ------------------------------------------------------------------
    # Check 2: ML Kit Reflection Registrar Gate
    # ------------------------------------------------------------------
    c2_errors: List[str] = []
    registrars: List[str] = []
    for meta in app_elem.iter("meta-data"):
        val = meta.get(f"{ANDROID_NS}value", "")
        name = meta.get(f"{ANDROID_NS}name", "")
        if val == REGISTRAR_VALUE and name.startswith(REGISTRAR_PREFIX):
            fqcn = name[len(REGISTRAR_PREFIX):].strip()
            if fqcn:
                registrars.append(fqcn)

    if not registrars:
        c2_errors.append("No ComponentRegistrar meta-data entries discovered in merged release manifest")
    else:
        for reg in sorted(set(registrars)):
            c2_errors.extend(
                verify_class_survived_r8(
                    fqcn=reg,
                    require_noarg_init=True,
                    dex_index=dex_index,
                    mapping=mapping,
                    stripped_classes=stripped_classes,
                    stripped_members=stripped_members,
                )
            )

    if c2_errors:
        print("[FAIL] Check 2 (ML Kit Reflection Registrar Gate):")
        for err in c2_errors:
            print(f"  - {err}")
        failures.extend(c2_errors)
    else:
        print(
            f"[PASS] Check 2 (ML Kit Reflection Registrar Gate): "
            f"All {len(set(registrars))} ComponentRegistrar classes & <init>()V verified in DEX + R8 output:"
        )
        for reg in sorted(set(registrars)):
            print(f"  - {reg}")

    # ------------------------------------------------------------------
    # Check 3: Shizuku & Service Gate
    # ------------------------------------------------------------------
    c3_errors: List[str] = []
    for fqcn, need_init in REQUIRED_SHIZUKU_AND_SERVICE_CLASSES:
        c3_errors.extend(
            verify_class_survived_r8(
                fqcn=fqcn,
                require_noarg_init=need_init,
                dex_index=dex_index,
                mapping=mapping,
                stripped_classes=stripped_classes,
                stripped_members=stripped_members,
            )
        )

    if not dex_index.has_class("com.qingping.app.service.IShizukuGrantService$Stub"):
        c3_errors.append("com.qingping.app.service.IShizukuGrantService$Stub missing from release APK DEX")

    if not dex_index.has_method(
        "com.qingping.app.service.ShizukuGrantUserService",
        "grantWriteSecureSettings",
        "(Ljava/lang/String;)I",
    ):
        c3_errors.append(
            "ShizukuGrantUserService.grantWriteSecureSettings(String):int missing from release APK DEX"
        )

    if c3_errors:
        print("[FAIL] Check 3 (Shizuku & Service Gate):")
        for err in c3_errors:
            print(f"  - {err}")
        failures.extend(c3_errors)
    else:
        print(
            "[PASS] Check 3 (Shizuku & Service Gate): "
            "ShizukuGrantUserService, IShizukuGrantService (+Stub), and "
            "QingPingAccessibilityService verified in DEX + R8 output."
        )

    # ------------------------------------------------------------------
    # Check 4: APK Structure & Size
    # ------------------------------------------------------------------
    c4_errors: List[str] = []
    apk_size_bytes = apk_path.stat().st_size
    apk_size_mb = apk_size_bytes / (1024 * 1024)

    native_abis: Set[str] = set()
    native_so_count = 0
    for entry in apk_entries:
        if entry.startswith("lib/") and entry.endswith(".so"):
            parts = entry.split("/")
            if len(parts) >= 3:
                native_abis.add(parts[1])
                native_so_count += 1

    if native_abis != {"arm64-v8a"}:
        c4_errors.append(f"Expected native ABIs to be {{'arm64-v8a'}} only, found: {sorted(native_abis)}")

    if skip_rules_bytes is None:
        c4_errors.append("assets/skip_rules.json missing from release APK")
    else:
        try:
            parsed_rules = json.loads(skip_rules_bytes.decode("utf-8"))
            if not isinstance(parsed_rules, dict) or not parsed_rules:
                c4_errors.append("assets/skip_rules.json is empty or not a JSON object")
        except Exception as exc:
            c4_errors.append(f"assets/skip_rules.json is invalid JSON: {exc}")

    if c4_errors:
        print("[FAIL] Check 4 (APK Structure & Size):")
        for err in c4_errors:
            print(f"  - {err}")
        failures.extend(c4_errors)
    else:
        print(
            f"[PASS] Check 4 (APK Structure & Size): "
            f"size={apk_size_mb:.2f} MB ({apk_size_bytes:,} bytes), "
            f"dex_files={dex_count}, native_abis={sorted(native_abis)} ({native_so_count} .so files), "
            f"assets/skip_rules.json present ({len(skip_rules_bytes):,} bytes)."
        )

    if failures:
        print(f"\nVerification FAILED with {len(failures)} error(s).")
        return 1

    print("\nALL CHECKS PASSED.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
