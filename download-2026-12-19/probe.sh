curl -s --max-time 1 localhost:11345/logs/stream/muse-$1 > $1-live.log
grep -E "ERROR|ValueError|Maximum concurrency|GPU KV cache size|prefix caching|disabled|Exception|RuntimeError" $1-live.log|grep -v 'Route:'|tail -4|cut -c1-190
tail -c380 $1-live.log
nvidia-smi --query-gpu=memory.used,temperature.gpu,utilization.gpu --format=csv
