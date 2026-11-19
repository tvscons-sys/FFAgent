from functools import lru_cache
from pathlib import Path

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    app_name: str = "FF AI Support Assistant API"
    environment: str = "development"
    host: str = "0.0.0.0"
    port: int = 8000
    data_dir: Path = Path("../data")
    chroma_persist_directory: Path = Path("./storage/chroma")
    chroma_collection: str = "ff_support_documents"
    admin_metrics_database: Path = Path("./storage/admin_metrics.sqlite3")
    telemetry_database: Path = Path("./storage/vehicle_telemetry.sqlite3")
    telemetry_cache_ttl_seconds: int = 3600
    telemetry_default_vin: str = "ME3PA1AADT2000034"
    redis_url: str = "redis://localhost:6379/0"
    hf_embedding_model: str = "BAAI/bge-small-en-v1.5"
    hf_embedding_device: str = "cpu"
    hf_normalize_embeddings: bool = True
    hf_embedding_dimension: int = 384
    google_api_key: str = ""
    gemini_model: str = "gemini-2.0-flash"
    gemini_input_cost_inr_per_million: float = 0.0
    gemini_output_cost_inr_per_million: float = 0.0
    chunk_size: int = 800
    chunk_overlap: int = 120
    retrieval_top_k: int = 4
    rag_score_threshold: float = 0.55
    rag_request_timeout_seconds: float = 5.0
    supported_document_extensions: str = ".pdf,.docx,.txt,.md,.xlsx,.xlsm,.pptx"
    excel_row_as_chunk: bool = True
    excel_include_headers: bool = True
    pdf_chunk_strategy: str = "hybrid"
    pdf_chunk_size: int = 800
    pdf_chunk_overlap: int = 120

    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")


@lru_cache
def get_settings() -> Settings:
    return Settings()


settings = get_settings()