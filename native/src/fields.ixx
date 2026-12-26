module;

#include <jni.h>

export module modinjector.fields;

export {
    void JNICALL SetField(JNIEnv *env, jclass, jobject reflected, jobject self, jobject value);
    jobject JNICALL TrustedLookup(JNIEnv *env, jclass);
}
