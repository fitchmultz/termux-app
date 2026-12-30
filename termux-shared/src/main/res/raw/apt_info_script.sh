#!/bin/bash

parse_deb822_sources() {
	awk '
	function trim(s) {
		sub(/^[[:space:]]+/, "", s)
		sub(/[[:space:]]+$/, "", s)
		return s
	}
	function flush_stanza(    i, k, out_lines, n, types_val, enabled_val) {
		if (!in_stanza) return
		types_val = values["types"]
		enabled_val = tolower(values["enabled"])
		if (types_val ~ /(^|[[:space:]])deb([[:space:]]|$)/ && enabled_val !~ /^(no|false|0)$/) {
			n = 0
			for (i = 1; i <= order_count; i++) {
				k = order[i]
				if (k == "types" || k == "uris" || k == "suites" || k == "components") {
					out_lines[++n] = labels[k] ": " values[k]
				}
			}
			if (n > 0) {
				if (emitted > 0) print ""
				for (i = 1; i <= n; i++) print out_lines[i]
				emitted++
			}
		}
		split("", values)
		split("", labels)
		split("", order)
		order_count = 0
		current_key = ""
		in_stanza = 0
	}
	{
		sub(/\r$/, "")
		if ($0 ~ /^[[:space:]]*$/) {
			flush_stanza()
			next
		}
		if ($0 ~ /^[[:space:]]*#/) {
			next
		}
		if ($0 ~ /^[[:space:]]+/) {
			if (current_key != "") {
				cont = trim($0)
				if (cont != "") {
					if (values[current_key] != "") {
						values[current_key] = values[current_key] " " cont
					} else {
						values[current_key] = cont
					}
				}
			}
			next
		}
		colon = index($0, ":")
		if (colon > 1) {
			raw_name = trim(substr($0, 1, colon - 1))
			key = tolower(raw_name)
			val = trim(substr($0, colon + 1))
			in_stanza = 1
			if (!(key in labels)) {
				labels[key] = raw_name
				order[++order_count] = key
				values[key] = val
			} else if (val != "") {
				values[key] = (values[key] != "" ? values[key] " " val : val)
			}
			current_key = key
		} else {
			current_key = ""
		}
	}
	END {
		flush_stanza()
	}
	' "$1" 2>/dev/null || true
}

subscribed_repositories() {
	local sources_list="@TERMUX_PREFIX@/etc/apt/sources.list"
	local sources_dir="@TERMUX_PREFIX@/etc/apt/sources.list.d"
	local main_sources

	if [ -f "$sources_list" ]; then
		main_sources=$(grep -E '^[[:space:]]*deb[[:space:]]' "$sources_list" 2>/dev/null || true)

		if [ -n "$main_sources" ]; then
			echo "#### sources.list"
			printf "\`%s\`\n" "$main_sources"
		fi
	fi

	if [ ! -d "$sources_dir" ]; then
		return 0
	fi

	local filename repo_package supl_sources
	while IFS= read -r -d '' filename; do
		[ -f "$filename" ] || continue
		repo_package=$(dpkg -S "$filename" 2>/dev/null | cut -d : -f 1 || true)
		supl_sources=""

		case "$filename" in
			*.list)
				supl_sources=$(grep -E '^[[:space:]]*deb[[:space:]]' "$filename" 2>/dev/null || true)
				;;
			*.sources)
				supl_sources=$(parse_deb822_sources "$filename")
				;;
		esac

		if [ -n "$supl_sources" ]; then
			if [ -n "$repo_package" ]; then
				echo "#### $repo_package (sources.list.d/$(basename "$filename"))"
			else
				echo "#### sources.list.d/$(basename "$filename")"
			fi
			case "$filename" in
				*.sources)
					printf "\`\`\`\n%s\n\`\`\`\n" "$supl_sources"
					;;
				*)
					printf "\`%s\`  \n" "$supl_sources"
					;;
			esac
		fi
	done < <(find "$sources_dir" -maxdepth 1 ! -type d \( -name '*.list' -o -name '*.sources' \) -print0 | sort -z)
}

updatable_packages() {
	local update_err update_rc=0 list_out list_rc=0 updatable

	if [ "$(id -u)" = "0" ]; then
		echo "Running as root. Cannot check updatable packages."
		return 0
	fi

	update_err=$(apt -o APT::Update::Error-Mode=any update 2>&1 >/dev/null) || update_rc=$?
	if [ "$update_rc" -ne 0 ]; then
		echo "Failed to update package lists (apt update exited with status $update_rc)."
		if [ -n "$update_err" ]; then
			printf "\`\`\`\n%s\n\`\`\`\n" "$update_err"
		fi
		return 0
	fi

	list_out=$(apt list --upgradable 2>/dev/null) || list_rc=$?
	if [ "$list_rc" -ne 0 ]; then
		echo "Failed to list updatable packages (apt list --upgradable exited with status $list_rc)."
		return 0
	fi

	updatable=$(printf '%s\n' "$list_out" | tail -n +2)
	if [ -z "$updatable" ]; then
		echo "All packages up to date"
	else
		printf "\`\`\`\n%s\n\`\`\`\n\n" "$updatable"
	fi
}

output="
### Subscribed Repositories

$(subscribed_repositories)
##


### Updatable Packages

$(updatable_packages)
##

"

echo "$output"
