"""Judge the adapter in the candidate workspace, independently of the scripted reply."""
from runpy import run_path


def main():
    adapt = run_path("adapter.py")["adapt"]
    for value in (0, "value", None, [1, 2]):
        if adapt({"SDK_FIELD_0000": value}) != {"SDK_FIELD_0001": value}:
            print(f"SDK contract mismatch for {value!r}")
            return 1
    print("Passed 4 SDK contract examples")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
