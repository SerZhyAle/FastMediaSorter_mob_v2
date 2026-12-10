import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Parcelable;

import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * S5382 helper of scripts/devtest/intent-fuzz.ps1: starts SEND_MULTIPLE with a real list of URIs,
 * which `am start` cannot express. Runs on the device under app_process as the shell user.
 *
 * Arguments: component mimeType mode value
 *   mode uris    value = N         N file URIs in EXTRA_STREAM
 *   mode list    value = a,b,c     the given URIs in EXTRA_STREAM
 *   mode strings value = N         N Strings where URIs belong
 */
public final class IntentFuzzSendMany {
    private static final String PREFIX = "file:///sdcard/Download/intentfuzz/n";

    public static void main(String[] args) throws Exception {
        Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
        intent.setComponent(ComponentName.unflattenFromString(args[0]));
        intent.setType(args[1]);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        if (args[2].equals("strings")) {
            ArrayList<String> strings = new ArrayList<>();
            for (int i = 1; i <= Integer.parseInt(args[3]); i++) {
                strings.add(PREFIX + i + ".png");
            }
            intent.putStringArrayListExtra(Intent.EXTRA_STREAM, strings);
        } else {
            ArrayList<Parcelable> uris = new ArrayList<>();
            if (args[2].equals("list")) {
                for (String uri : args[3].split(",")) {
                    uris.add(Uri.parse(uri));
                }
            } else {
                for (int i = 1; i <= Integer.parseInt(args[3]); i++) {
                    uris.add(Uri.parse(PREFIX + i + ".png"));
                }
            }
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }

        Object service = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        for (Method method : service.getClass().getMethods()) {
            if (!method.getName().equals("startActivityAsUser")) {
                continue;
            }
            Class<?>[] types = method.getParameterTypes();
            Object[] values = new Object[types.length];
            boolean callerSet = false;
            for (int i = 0; i < types.length; i++) {
                if (types[i] == int.class) {
                    values[i] = 0;
                } else if (types[i] == Intent.class) {
                    values[i] = intent;
                    values[i + 1] = args[1];
                    i++;
                } else if (types[i] == String.class && !callerSet) {
                    values[i] = "com.android.shell";
                    callerSet = true;
                }
            }
            System.out.println("startActivity result " + method.invoke(service, values));
            return;
        }
        System.out.println("Error: startActivityAsUser not found");
    }
}
