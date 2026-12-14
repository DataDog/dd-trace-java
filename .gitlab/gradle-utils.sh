#!/usr/bin/env bash

collapse_gradle_stacktraces() (
  # Count UTF-8 bytes and stream each section without storing its contents.
  LC_ALL=C exec awk -v prefix="gradle_exception_${BASHPID:-$$}" -v timestamp="$(date +%s)" '
    BEGIN {
      limit = 64 * 1024
      separator = "=============================================================================="
    }

    function close_section() {
      if (section_bytes) {
        printf "\033[0Ksection_end:%s:%s\r\033[0K\n", timestamp, section
        section_bytes = 0
      }
    }

    function print_folded(line,    bytes) {
      line = "\033[31m" line "\033[39m"
      bytes = length(line) + 1
      if (section_bytes + bytes > limit) {
        close_section()
      }
      if (bytes <= limit) {
        if (!section_bytes) {
          section = prefix "_" ++count
          printf "\033[0Ksection_start:%s:%s[collapsed=true]\r\033[0K\033[1;31mGRADLE STACKTRACE\033[0m (click to expand or collapse)\n", timestamp, section
        }
        section_bytes += bytes
      }
      print line
    }

    function print_report_line(line,    text, folded) {
      text = line
      if (index(text, "\033")) {
        gsub(/\033\[[0-9;]*m/, "", text)
      }

      if (text == "* Exception is:") {
        close_section()
        in_exception = in_message = folded = 1
      } else if (in_exception) {
        # Gradle prints each throwable message before its frames, including messages with newlines.
        if (text ~ /^[[:space:]]*(at .+[.].+\(.*\)|[.][.][.] [0-9]+ more|\[CIRCULAR REFERENCE:.*)$/) {
          in_message = 0
          folded = 1
        } else if (text ~ /^[[:space:]]*(Caused by: |Cause [0-9]+: |Suppressed: )/) {
          in_message = folded = 1
        } else if (text == separator || text ~ /^(\* (Where|What went wrong|Try):$|FAILURE:|BUILD (FAILED|SUCCESSFUL)( |$)|[0-9]+: .* failed with an exception\.$)/) {
          in_exception = 0
        } else if (in_message && (tolower(text) ~ /^[[:space:]]*(warn(ing)?([[:space:]]|:)|\[warn(ing)?\]|w: |slf4j:|\[incubating\]|deprecated gradle features were used in this build)/ ||
                                 text ~ /:[0-9]+: warning:/)) {
          in_message = 0
        } else {
          # Match Unicode whitespace in the byte-oriented locale.
          folded = in_message || (section_bytes && text ~ /^([[:space:]\034-\037]|\341\232\200|\342\200[\200-\206\210-\212\250\251]|\342\201\237|\343\200\200)*$/)
        }
      }

      if (folded) {
        print_folded(text)
      } else {
        close_section()
        print line
      }
    }

    {
      if (!index($0, "\r")) {
        print_report_line($0)
        next
      }
      sub(/\r$/, "")
      line_count = split($0, lines, "\r")
      if (!line_count) {
        print_report_line("")
      }
      for (i = 1; i <= line_count; i++) {
        print_report_line(lines[i])
      }
    }

    END { close_section() }
  '
)

run_gradle() (
  local stderr_dir
  stderr_dir=$(mktemp -d) || { ./gradlew "$@"; exit $?; }
  trap 'rm -rf -- "$stderr_dir"' EXIT

  local stderr_pipe="$stderr_dir/stderr"
  local failure_file="$stderr_dir/failure"
  mkfifo "$stderr_pipe" || { ./gradlew "$@"; exit $?; }

  local sgr=$'\033\\[[0-9;]*m'
  local failure_report="/^($sgr)*FAILURE:/,\$"
  # Hold the failure report until Gradle finishes writing stdout.
  sed -Eu "$failure_report{
    w $failure_file
    d
  }" < "$stderr_pipe" >&2 &
  local stderr_pid=$!

  local gradle_status=0
  ./gradlew "$@" 2>"$stderr_pipe" || gradle_status=$?
  wait "$stderr_pid" || :

  if [ -s "$failure_file" ]; then
    if [ "$gradle_status" -eq 0 ]; then
      cat "$failure_file" >&2 || :
    else
      collapse_gradle_stacktraces < "$failure_file" >&2 || cat "$failure_file" >&2 || :
    fi
  fi
  exit "$gradle_status"
)
