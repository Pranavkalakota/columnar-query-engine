"""Writes the pyarrow Parquet fixtures; run with pyarrow 21 to regenerate."""
import datetime
import math
import pathlib

import pyarrow as pa
import pyarrow.parquet as pq

HERE = pathlib.Path(__file__).parent
N = 1000


def column(f, nulls_every=0):
    return [None if nulls_every and i % nulls_every == 0 else f(i) for i in range(N)]


def table():
    return pa.table({
        "i8": pa.array(column(lambda i: i % 200 - 100, 7), pa.int8()),
        "i16": pa.array(column(lambda i: i * 11 - 16000), pa.int16()),
        "i32": pa.array(column(lambda i: i * 70001 - 2**30, 5), pa.int32()),
        "u16": pa.array(column(lambda i: i * 21, 3), pa.uint16()),
        "i64": pa.array(column(lambda i: (i - 1500) * 2**40, 2), pa.int64()),
        "f32": pa.array(column(lambda i: i / 8 - 100, 9), pa.float32()),
        "f64": pa.array(column(lambda i: math.nan if i % 13 == 0 else i * 1.5 - 7, 11), pa.float64()),
        "b": pa.array(column(lambda i: i % 3 == 0, 4), pa.bool_()),
        "dt": pa.array(column(lambda i: datetime.date(1970, 1, 1) + datetime.timedelta(days=i * 7 - 9000), 6),
                       pa.date32()),
        "few": pa.array(column(lambda i: ["red", "green", "blue", ""][i % 4], 8), pa.string()),
        "many": pa.array(column(lambda i: f"row-{i}-" + "é" * (i % 5)), pa.large_string()),
        "none": pa.array([None] * N, pa.string()),
    })


def write(name, **options):
    pq.write_table(table(), HERE / f"{name}.parquet", **options)


write("v1-snappy-small-pages", data_page_size=512, row_group_size=400, compression="snappy")
write("v2-snappy-fallback", data_page_version="2.0", data_page_size=1024, dictionary_pagesize_limit=256, write_batch_size=64,
      row_group_size=600, compression="snappy")
write("v2-gzip-plain", data_page_version="2.0", use_dictionary=False, row_group_size=N, compression="gzip")
write("v1-uncompressed-stats", row_group_size=100, compression="none", write_statistics=True)
