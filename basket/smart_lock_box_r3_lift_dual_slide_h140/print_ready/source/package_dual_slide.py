"""The supplier package entry point for the H140 flush-lift revision."""
import runpy
from pathlib import Path
runpy.run_path(str(Path(__file__).resolve().with_name('package_h140.py')), run_name='__main__')
