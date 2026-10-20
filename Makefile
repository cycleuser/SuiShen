# The everyday loop: build, install, verify. Everything sources scripts/env.sh,
# so JAVA_HOME / ANDROID_HOME / GRADLE_BIN only have to be set once (or in .env.local).

.PHONY: help build debug install smoke selftest models library logs devices env clean unlock lock

help:
	@echo "make build      release APK"
	@echo "make debug      debug APK"
	@echo "make install    install + accessibility + runtime permissions"
	@echo "make unlock     wake the phone, get past the PIN, hold the screen lit"
	@echo "make lock       put the lock back and stop holding the screen lit"
	@echo "make selftest   run the on-device suite (exit 1 on a failed stage)"
	@echo "make models     load every model on the phone and report each one"
	@echo "make smoke      build + install + selftest"   # the commit gate
	@echo "make library    rebuild the shelf from \$$ZIM_DIR and push it"
	@echo "make logs [m]   tail the app log, optionally one module"
	@echo "make devices    adb devices + what is installed"
	@echo "make env        print the toolchain this would use"
	@echo "make clean      remove build outputs and the extracted library"

build:
	@scripts/build.sh

debug:
	@scripts/build.sh debug

install:
	@scripts/install.sh $(APK)

unlock:
	@scripts/unlock.sh

lock:
	@scripts/unlock.sh --lock

selftest:
	@TIMEOUT=$(or $(TIMEOUT),600) scripts/selftest.sh

models:
	@TIMEOUT=$(or $(TIMEOUT),900) scripts/model_survey.sh

smoke: build
	@scripts/install.sh $(APK)
	@TIMEOUT=$(or $(TIMEOUT),600) scripts/selftest.sh

library:
	@scripts/push_library.sh

logs:
	@scripts/logs.sh $(MODULE)

devices:
	@source scripts/env.sh && $${adb} devices && $${adb} shell pm list packages | grep cycleuser || true

env:
	@source scripts/env.sh && echo "JAVA_HOME=$${JAVA_HOME}" && echo "ANDROID_HOME=$${ANDROID_HOME}" && \
	  echo "gradle=$${gradle}" && echo "adb=$${adb}" && echo "pkg=$${pkg}" && echo "ZIM_DIR=$${ZIM_DIR}" && \
	  $${adb} shell getprop ro.product.model 2>/dev/null || true

clean:
	@rm -rf app/build build/library && echo "cleaned"
