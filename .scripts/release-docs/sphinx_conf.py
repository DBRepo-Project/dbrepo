"""Only the two supported public clients belong in the release reference."""
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path("lib/python").resolve()))
project = "DBRepo Python client"
release = os.environ["CLIENT_VERSION"]
html_title = f"{project} {release}"
html_theme = "furo"
extensions = ["sphinx.ext.autodoc", "sphinx.ext.napoleon"]
exclude_patterns = ["source", "build"]
html_show_sourcelink = False


def fenced_examples(app, what, name, obj, options, lines):
    code = False
    rendered = []
    for line in lines:
        if line.strip().startswith("```"):
            code = not code
            rendered.extend([".. code-block:: python", ""] if code else [""])
        else:
            rendered.append("    " + line if code else line)
    lines[:] = rendered


def setup(app):
    app.connect("autodoc-process-docstring", fenced_examples, priority=100)
