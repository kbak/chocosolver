"""Common paths, validation helpers, and JSON element helpers."""
from pathlib import Path

STUDY_ROOT = Path(__file__).resolve().parents[1]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def named(elements):
    result = {element['ident']: element for element in elements}
    require(len(result) == len(elements), 'Unexpected repeated declaration')
    return result
