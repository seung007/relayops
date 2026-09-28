import os

from .gemini import GeminiProvider
from .local_baseline import LocalBaselineProvider


def build_provider():
    provider = os.getenv("AI_PROVIDER", "local").strip().lower()
    if provider == "local":
        return LocalBaselineProvider()
    if provider == "gemini":
        return GeminiProvider()
    raise RuntimeError(f"Unsupported AI_PROVIDER: {provider}")
