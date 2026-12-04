"""Schedule repeats serially within each case and concurrently across cases."""
from collections import deque
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait


def run_trials(cases, repeat, parallel_cases, execute):
    if min(repeat, parallel_cases) < 1 or len({case["id"] for case in cases}) != len(cases):
        raise ValueError("Batch requires positive repeat/concurrency and distinct case IDs")
    if parallel_cases == 1:
        return [execute(case) for _ in range(repeat) for case in cases]

    ready = deque((case, repeat) for case in cases)
    active = {}
    statuses = []
    with ThreadPoolExecutor(max_workers=parallel_cases) as pool:
        while ready or active:
            while ready and len(active) < parallel_cases:
                case, remaining = ready.popleft()
                active[pool.submit(execute, case)] = (case, remaining)
            finished, _ = wait(active, return_when=FIRST_COMPLETED)
            for future in finished:
                case, remaining = active.pop(future)
                statuses.append(future.result())
                if remaining > 1:
                    ready.append((case, remaining - 1))
    return statuses
