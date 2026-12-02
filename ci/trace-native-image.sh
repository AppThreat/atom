#!/usr/bin/env bash

# Trace the atom executable using Graal native-image-agent to collect reachability metadata
#
# bash ci/trace-native-image.sh java <file path>
# bash ci/trace-native-image.sh js <file path>
# bash ci/trace-native-image.sh py <file path>
# bash ci/trace-native-image.sh c <file path>

# sdk use java 25.0.2-graalce

# sbt clean stage
./atom.sh -J-XX:MinRAMPercentage=30 -J-XX:MaxRAMPercentage=90 -J-agentlib:native-image-agent=config-merge-dir=src/main/resources/META-INF/native-image reachables -l $1 -o /tmp/app.atom -s /tmp/reachables.slices.json $2
./atom.sh -J-XX:MinRAMPercentage=30 -J-XX:MaxRAMPercentage=90 -J-agentlib:native-image-agent=config-merge-dir=src/main/resources/META-INF/native-image usages -l $1 -o /tmp/app.atom -s /tmp/usages.slices.json $2
rm /tmp/app.atom /tmp/reachables.slices.json /tmp/usages.slices.json

# The tracing agent records only what these runs happened to exercise, so the metadata that the
# image needs on every run is generated from the runtime classpath instead, by rules (JavaParser AST
# nodes, Babel nodes, Scala lazy val fields, Scala enumerations, h2 file systems and data types,
# service providers and bundled resources). The generated entries live in
# src/main/resources/META-INF/native-image/io.appthreat/atom-generated/reachability-metadata.json,
# which config-merge-dir never reads or writes. A trace can still record the same types again in
# the traced file next to it, so run the generator after every trace, and after every dependency
# change. It rewrites the generated file and drops the traced entries that it already covers:
sbt "Test / runMain io.appthreat.atom.nativeimage.GenerateNativeMetadata"

# Verify that the generated and traced files agree with the classpath and that the JavaParser,
# Babel and legacy entries are present:
# sbt "testOnly *NativeImageReflectionTests"
# bash ci/native-image.sh
# bash ci/native-smoke.sh target/graalvm-native-image/atom
