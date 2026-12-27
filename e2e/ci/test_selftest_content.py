"""The crawl's content checks on the synthetic pages of ci/selftest_content.py, as pytest-playwright tests (no Jenkins).

    python -m pytest e2e/ci/test_selftest_content.py --browser chromium        (or --browser-channel chrome)

pytest-playwright gives each test a fresh `page` (its --tracing retain-on-failure / --screenshot options apply).
test_h1_rules (no browser) replays recorded rows and synthetic findings through the H1 fail rules (ci/selftest_h1.py);
it lives here so that the workflow's selftest step runs it too."""
import ast
import importlib.util
from pathlib import Path

import pytest

_spec = importlib.util.spec_from_file_location("bc_selftest", Path(__file__).resolve().parent / "selftest_content.py")
selftest = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(selftest)


@pytest.mark.parametrize("name", list(selftest.PAGES))
def test_content_checks(page, name):
    good, lines = selftest.check_page(page, name)
    print("\n".join(lines))
    assert good, "\n".join(lines)


_h1spec = importlib.util.spec_from_file_location("bc_selftest_h1", Path(__file__).resolve().parent / "selftest_h1.py")
selftest_h1 = importlib.util.module_from_spec(_h1spec)
_h1spec.loader.exec_module(selftest_h1)


def test_h1_rules():
    good, lines = selftest_h1.check_all()
    print("\n".join(lines))
    assert good, "\n".join(x for x in lines if not x.startswith("PASS"))


def _load_variants():
    """variants() of r17/s39.py with a recording note(); the module itself needs Jenkins and a browser, so only the
    function is taken from its source (as selftest_content.py does for crawl.py)."""
    src = Path(__file__).resolve().parent.parent / "r17" / "s39.py"
    node = next(n for n in ast.parse(src.read_text()).body if isinstance(n, ast.FunctionDef) and n.name == "variants")
    notes = []
    ns = {"note": lambda sec, what, **kw: notes.append((sec, what, kw))}
    exec(compile(ast.Module(body=[node], type_ignores=[]), str(src), "exec"), ns)
    return ns["variants"], notes


UPPER = "ID in upper case"
OTHERS = {"x.y", "id~1 (8.3 short name)", "no-such-id.VALUES", "id.xml"}


def test_variants_skip_the_upper_case_spelling_of_an_id_without_letters():
    # #197: the incident of the failing run, whose 6 random characters were all digits
    variants, notes = _load_variants()
    labels = [label for _, label in variants("20261204-011542-240160", (".xml",))]
    assert UPPER not in labels
    assert OTHERS <= set(labels), labels
    assert len(notes) == 1 and notes[0][0] == "P" and notes[0][2]["id"] == "20261204-011542-240160", notes


@pytest.mark.parametrize("rid", ["20261204-011542-24016a", "20261204-011542-a40160",
                                 "3f2a9c1e-7b4d-4e8a-9c3b-1d2e3f4a5b6c"])
def test_variants_keep_the_upper_case_spelling_of_an_id_with_a_letter(rid):
    variants, notes = _load_variants()
    paths = dict((label, path) for path, label in variants(rid, (".xml",)))
    assert paths[UPPER] == rid.upper() + "/" != rid + "/"
    assert OTHERS <= set(paths), paths
    assert not notes, notes
