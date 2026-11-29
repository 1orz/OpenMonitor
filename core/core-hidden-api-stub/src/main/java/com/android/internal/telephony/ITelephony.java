package com.android.internal.telephony;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

/**
 * Compile-time stub for the framework's hidden ITelephony binder interface.
 * The real implementation lives in the system bootclasspath (framework.jar);
 * this module is wired as compileOnly so the Android runtime substitutes the
 * actual Binder proxy at load time.
 *
 * Method declarations here exist only to satisfy compilation. Actual
 * invocation goes through reflection so that signatures that drift across
 * SDK levels can be resolved at runtime.
 */
public interface ITelephony extends IInterface {

    abstract class Stub extends Binder implements ITelephony {

        public static ITelephony asInterface(IBinder obj) {
            throw new RuntimeException("STUB");
        }
    }
}
