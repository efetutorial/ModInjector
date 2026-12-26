module;

#include <exception>
#include <stdexcept>
#include <string>
#include <jni.h>
#include <jvmti.h>

export module modinjector.errors;

export {
    // A Java exception is already pending: C++ code is left, and Java sees that exception
    struct JavaException : std::exception {
        const char *what() const noexcept override { return "Java exception"; }
    };

    std::string ErrorName(jvmtiError error);
    void Check(jvmtiError error, const char *action); // throws when the JVMTI call has failed
    void CheckJava(JNIEnv *env); // throws JavaException when the last JNI calls have failed
    void ThrowInJava(JNIEnv *env, const char *message);
    void LogError(const char *message);

    // A C++ exception must not get into frames of the JVM. Guard<Function>::Call is the function to give to the JVM:
    // errors of natives become Java exceptions, errors of JVMTI events are logged.
    template<auto Function>
    struct Guard;

    template<typename Result, typename... Args, Result (JNICALL *Native)(JNIEnv *, Args...)>
    struct Guard<Native> {
        static Result JNICALL Call(JNIEnv *env, Args... args) {
            try {
                return Native(env, args...);
            } catch (const JavaException &) {
            } catch (const std::exception &error) {
                ThrowInJava(env, error.what());
            }
            return Result();
        }
    };

    template<typename... Args, void (JNICALL *Event)(jvmtiEnv *, Args...)>
    struct Guard<Event> {
        static void JNICALL Call(jvmtiEnv *jvmti, Args... args) {
            try {
                Event(jvmti, args...);
            } catch (const std::exception &error) {
                LogError(error.what());
            }
        }
    };
}
