package one.meshcore.android;

import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.ContextWrapper;
import android.content.Intent;
import androidx.compose.ui.platform.AndroidUriHandler;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class WhatsNewUriHandlerFailureTest {
    private static final String NOTES_URL = "https://github.com/MeshCore-One/MeshCoreOne/releases/tag/v1.9.0";
    private static final String SUPPORT_URL = "https://github.com/sponsors/Avi0n";
    private static final String NO_HANDLER = "Controlled context has no ACTION_VIEW receiver";

    @Test
    public void bothFooterUrisWrapActivityNotFoundWithOriginalCause() {
        for (String uri : new String[] {NOTES_URL, SUPPORT_URL}) {
            ActivityNotFoundException missingReceiver = new ActivityNotFoundException(NO_HANDLER);
            List<Intent> attempts = new ArrayList<>();
            ContextWrapper context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
                @Override
                public void startActivity(Intent intent) {
                    attempts.add(new Intent(intent));
                    throw missingReceiver;
                }
            };
            AndroidUriHandler handler = new AndroidUriHandler(context);
            try {
                handler.openUri(uri);
                fail("Expected AndroidUriHandler to wrap ActivityNotFoundException");
            } catch (IllegalArgumentException failure) {
                assertSame(missingReceiver, failure.getCause());
            }
            assertEquals(1, attempts.size());
            assertEquals(Intent.ACTION_VIEW, attempts.get(0).getAction());
            assertEquals(uri, attempts.get(0).getDataString());
        }
    }
}
