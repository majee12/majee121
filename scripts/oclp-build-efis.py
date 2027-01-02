# Builds one EFI per model with OpenCore Legacy Patcher's own defaults for that model, as its app does.
# usage: python build_efis.py OCLP_FOLDER OUT_FOLDER MODEL|all
import logging, sys, shutil, traceback, zipfile
from pathlib import Path

oclp, out, wanted = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), sys.argv[3]
sys.path.insert(0, str(oclp))
sys.argv = sys.argv[:1]  # OCLP reads the command line itself
logging.basicConfig(level=logging.INFO, format="%(message)s")

from opencore_legacy_patcher import constants
from opencore_legacy_patcher.datasets import model_array
from opencore_legacy_patcher.detections import device_probe
from opencore_legacy_patcher.efi_builder import build
from opencore_legacy_patcher.support import defaults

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
        build.BuildOpenCore(model, c)
        efi = c.opencore_release_folder / "EFI"
        if not (efi / "OC/config.plist").is_file():
            raise RuntimeError("no config.plist")
        with zipfile.ZipFile(out / (model.replace(",", "_") + ".zip"), "w", zipfile.ZIP_DEFLATED) as z:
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
