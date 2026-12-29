.PHONY: lint test check build android-test

lint:
	./gradlew --no-daemon lintDebug

test:
	./gradlew --no-daemon testDebugUnitTest

check:
	./gradlew --no-daemon testDebugUnitTest lintDebug

build:
	./gradlew --no-daemon assembleDebug

android-test:
	./gradlew --no-daemon connectedDebugAndroidTest
