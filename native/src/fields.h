#pragma once

#include <jni.h>

void JNICALL SetField(JNIEnv *env, jclass, jobject reflected, jobject self, jobject value);
jobject JNICALL TrustedLookup(JNIEnv *env, jclass);
