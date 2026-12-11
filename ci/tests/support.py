"""Loads the hyphen-named ci/ scripts as modules, once per test run."""
import importlib.util
from pathlib import Path
import sys

CI = Path(__file__).resolve().parents[1]
# The scripts import their sibling release_modules, which python3 ci/<script>.py finds by itself.
if str(CI) not in sys.path:
    sys.path.insert(0, str(CI))


def load_script(name):
    """Return ci/<name>.py as a module, executing it only the first time it is asked for."""
    key = f"ci_script_{name.replace('-', '_')}"
    if key not in sys.modules:
        spec = importlib.util.spec_from_file_location(key, CI / f"{name}.py")
        module = importlib.util.module_from_spec(spec)
        sys.modules[key] = module
        try:
            spec.loader.exec_module(module)
        except BaseException:
            del sys.modules[key]
            raise
    return sys.modules[key]
