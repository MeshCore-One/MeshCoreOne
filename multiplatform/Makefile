MULTIPLATFORM_MK_DIR := $(dir $(lastword $(MAKEFILE_LIST)))
REPO_ROOT := $(abspath $(MULTIPLATFORM_MK_DIR)/..)

.PHONY: check-parity sync-strings verify verify-release

# dev is the iOS source of truth. These targets gate the Kotlin port.
PYTHON ?= python3

check-parity: ## Fail if Android static hazards, Material symbols, or FFI wiring regress
	$(PYTHON) $(REPO_ROOT)/multiplatform/multiplatform-scripts/check-android-hazards.py
	$(PYTHON) $(REPO_ROOT)/multiplatform/multiplatform-scripts/generate-material-symbols.py --check-unused
	@if [ -f "$(REPO_ROOT)/scripts/check-ffi-wiring.py" ]; then $(PYTHON) "$(REPO_ROOT)/scripts/check-ffi-wiring.py"; fi

sync-strings: ## Regenerate Android strings.xml and locales_config.xml from iOS strings
	$(PYTHON) $(REPO_ROOT)/multiplatform/multiplatform-scripts/strings-to-compose.py \
		--ios-root $(REPO_ROOT)/MC1/Resources/Localization \
		--out-root $(REPO_ROOT)/multiplatform/core/resources/src/main/res \
		--supplement-root $(REPO_ROOT)/multiplatform/localization-supplement \
		--android-app-res $(REPO_ROOT)/multiplatform/androidApp/src/main/res

verify: check-parity ## Run host verification suite and Play delta tests after parity checks
	cd $(MULTIPLATFORM_MK_DIR) && ./gradlew verifyHost verifyPlayDelta

verify-release: ## Run release lint, packaging, and 16 KB alignment checks
	cd $(MULTIPLATFORM_MK_DIR) && ./gradlew verifyRelease -Pmc1.allowUnsignedRelease=true
