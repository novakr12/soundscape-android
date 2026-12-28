.PHONY: lint test check build

lint:
	./gradlew --no-daemon lintDebug

test:
	./gradlew --no-daemon testDebugUnitTest

check:
	./gradlew --no-daemon testDebugUnitTest lintDebug

build:
	./gradlew --no-daemon assembleDebug
