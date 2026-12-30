#!/bin/bash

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
				if grep -Eiq '^[[:space:]]*Types:([^#]*[[:space:]])?deb([[:space:]]|$)' "$filename" 2>/dev/null; then
					supl_sources=$(grep -Ei '^[[:space:]]*(Types|URIs|Suites|Components|Enabled):' "$filename" 2>/dev/null || true)
				fi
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

	update_err=$(apt update 2>&1 >/dev/null) || update_rc=$?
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
