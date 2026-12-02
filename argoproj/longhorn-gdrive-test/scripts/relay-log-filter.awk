# BOXP-891 §9.1-1: the relay runs rclone at DEBUG only to see Drive rate limits.
# Pass only pacer retries, HTTP 403/429, NOTICE and ERROR lines; drop every line
# that could carry a secret (tokens, client secret, S3 auth key, rclone's
# "starting with parameters" / "from environment variable" lines). POSIX awk
# (busybox in the rclone image, mawk/gawk in CI).
/access_token|refresh_token|client_secret|client_id|[Aa]uthorization|Bearer|auth-key|auth_key|AUTH_KEY|environment variable|starting with parameters|token=|secret=|password/ { next }
/pacer:|Error 403|Error 429|[Rr]ate ?[Ll]imit|quotaExceeded| NOTICE: | ERROR : / { print; fflush() }
