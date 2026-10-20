# 全部负载轮次（原始状态不改写）

所有速率为全体合计。原驱动与分片驱动分开；不把短测或无效发压视为长期容量。完整SHA、原始字段和PG检查见同名JSON。

| Run | 分类 | 连接/总更新s/时长s | apply p95/p99 ms | 耐久通知p95 ms | 树RSS峰MiB | 清理 |
|---|---|---:|---:|---:|---:|---|
| load-affinity-hot100-100-20-sharded2 | PASS | 100/100/20 | 23.10/36.94 | 987.78 | 2012.41 | True |
| load-affinity-hot100-100-60 | INVALID_ROUTING | 100/100/60 | 27.06/41.48 | 984.97 | 1893.96 | True |
| load-affinity-hot100-100-60-routerfix | PASS | 100/100/60 | 28.50/48.85 | 988.08 | 1960.51 | True |
| load-affinity-hot100-100-600-4g | PASS | 100/100/600 | 28.27/58.26 | 984.38 | 3111.78 | True |
| load-affinity-hot100-200-60 | PASS | 100/200/60 | 49.89/137.61 | 994.47 | 1987.84 | True |
| load-affinity-hot16-50-20-r1 | PASS | 16/50/20 | 19.42/42.85 | 986.16 | 1708.58 | True |
| load-affinity-hot16-50-20-r2 | PASS | 16/50/20 | 16.94/20.69 | 977.35 | 1716.07 | True |
| load-affinity-hot16-50-20-r3 | PASS | 16/50/20 | 16.56/21.95 | 977.03 | 1724.34 | True |
| load-affinity-hot250-25-20 | INVALID_DRIVER | 250/25/20 | 70.84/94.64 | 1025.43 | 1804.07 | True |
| load-affinity-hot250-25-20-sharded2 | PASS | 250/25/20 | 42.11/84.72 | 1009.36 | 1970.18 | True |
| load-affinity-hot32-100-60 | PASS | 32/100/60 | 15.33/22.38 | 972.77 | 1763.53 | True |
| load-affinity-hot32-125-60 | PASS | 32/125/60 | 14.77/23.91 | 975.46 | 1802.79 | True |
| load-affinity-hot32-200-60 | PASS | 32/200/60 | 18.84/85.51 | 991.10 | 1848.61 | True |
| load-affinity-hot32-200-600-4g | MEASURED_PASS_WRAPPER_FAILED_127 | 32/200/600 | 15.30/36.20 | 974.40 | 3341.65 | True |
| load-affinity-hot32-75-60 | PASS | 32/75/60 | 15.54/20.61 | 974.94 | 1749.62 | True |
| load-affinity-hot500-25-20-sharded4 | INVALID_DRIVER | 500/25/20 | 103.54/145.94 | 1050.25 | 2410.31 | True |
| load-spread-hot100-100-60 | PASS | 100/100/60 | 28.33/49.34 | 987.46 | 1925.00 | True |
| load-spread-hot100-200-60 | INVALID_DRIVER | 100/200/60 | 36.97/61.17 | 993.25 | 1908.04 | True |
| load-spread-hot16-50-120 | PASS | 16/50/120 | 22.49/27.56 | 972.95 | 1807.91 | True |
| load-spread-hot16-50-120-snapshot | INTERRUPTED_RUNTIME_TEARDOWN | —/—/— | —/— | — | — | None |
| load-spread-hot16-50-20-r1 | PASS | 16/50/20 | 22.29/28.03 | 972.02 | 1735.52 | True |
| load-spread-hot16-50-20-r2 | PASS | 16/50/20 | 22.22/27.04 | 988.37 | 1740.16 | True |
| load-spread-hot16-50-20-r3 | PASS | 16/50/20 | 23.97/28.44 | 977.45 | 1727.47 | True |
| load-spread-hot16-50-600 | PROTECTIVE_ABORT | None/None/None | —/— | — | 2050.08 | True |
| load-spread-hot32-100-60 | PASS | 32/100/60 | 20.24/24.55 | 973.04 | 1817.94 | True |
| load-spread-hot32-125-60 | PASS | 32/125/60 | 21.47/48.73 | 974.07 | 1815.76 | True |
| load-spread-hot32-200-60 | PASS | 32/200/60 | 14.38/25.82 | 976.53 | 1869.33 | True |
| load-spread-hot32-200-600-4g | PASS | 32/200/600 | 13.92/26.70 | 972.28 | 3426.73 | True |
| load-spread-hot32-75-60 | PASS | 32/75/60 | 21.59/29.56 | 974.41 | 1795.71 | True |
