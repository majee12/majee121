# Builds one EFI per model with OpenCore Legacy Patcher's own defaults for that model, as its app does.
# usage: python build_efis.py OCLP_FOLDER OUT_FOLDER MODEL|all
import hashlib, logging, sys, shutil, traceback, zipfile
from pathlib import Path

oclp, out = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve()
# "all", a model, or a model followed by the settings the app copies: "MacBookAir7,2 level=Moderate verbose=on"
wanted, *settings = sys.argv[3].split() or ["all"]
sys.path.insert(0, str(oclp))
sys.argv = sys.argv[:1]  # OCLP reads the command line itself
logging.basicConfig(level=logging.INFO, format="%(message)s")

from opencore_legacy_patcher import constants
from opencore_legacy_patcher.datasets import model_array
from opencore_legacy_patcher.detections import device_probe
from opencore_legacy_patcher.efi_builder import build
from opencore_legacy_patcher.support import defaults

from opencore_legacy_patcher.datasets import smbios_data

# What each setting may be, and what it sets in OCLP.
ON_OFF = {"on": True, "off": False}
SETTINGS = {
    "spoof": ({m: m for m in smbios_data.smbios_dictionary}, ["override_smbios"]),
    "level": ({v: v for v in ("None", "Minimal", "Moderate", "Advanced")}, ["serial_settings"]),
    "verbose": (ON_OFF, ["verbose_debug"]),
    "kextdebug": (ON_OFF, ["kext_debug"]),
    "picker": (ON_OFF, ["showpicker"]),
    "timeout": ({v: int(v) for v in ("0", "5", "10", "30")}, ["oc_timeout"]),
    "sip": ({"enabled": True, "lowered": False}, ["sip_status"]),
    "secureboot": (ON_OFF, ["secure_status"]),
    "amfi": ({"disabled": True}, ["disable_amfi", "disable_cs_lv"]),
}
overrides = {}
for item in settings:
    name, _, value = item.partition("=")
    if name not in SETTINGS or value not in SETTINGS[name][0]:
        sys.exit(f"Unknown setting: {item}")
    for variable in SETTINGS[name][1]:
        overrides[variable] = SETTINGS[name][0][value]
if wanted != "all" and wanted not in model_array.SupportedSMBIOS:
    sys.exit(f"OCLP does not support {wanted}")
if wanted == "all" and settings:
    sys.exit("Settings need one model, not all")
# The same name the app works out, so that it can't pick up a build made with other settings.
suffix = "-" + hashlib.sha1(" ".join([wanted] + sorted(settings)).encode()).hexdigest()[:8] if settings else ""
models = model_array.SupportedSMBIOS if wanted == "all" else [wanted]
out.mkdir(parents=True, exist_ok=True)
failed = []
for model in models:
    try:
        c = constants.Constants()
        c.payload_path = oclp / "payloads"
        c.current_path = out / "work"
        c.current_path.mkdir(exist_ok=True)
        c.computer = device_probe.Computer()
        c.custom_model = model
        c.gui_mode = True
        defaults.GenerateDefaults(model, False, c)
        for variable, value in overrides.items():  # after the defaults, which would undo them
            setattr(c, variable, value)
        build.BuildOpenCore(model, c)
        efi = c.opencore_release_folder / "EFI"
        if not (efi / "OC/config.plist").is_file():
            raise RuntimeError("no config.plist")
        with zipfile.ZipFile(out / (model.replace(",", "_") + suffix + ".zip"), "w", zipfile.ZIP_DEFLATED) as z:
            for f in sorted(efi.rglob("*")):
                if f.is_file():
                    z.write(f, "EFI/" + f.relative_to(efi).as_posix())
        shutil.rmtree(c.current_path)
    except BaseException:
        traceback.print_exc()
        failed.append(model)
print(f"Built {len(models) - len(failed)} of {len(models)}")
if failed:
    print("FAILED: " + " ".join(failed))
    sys.exit(1)
