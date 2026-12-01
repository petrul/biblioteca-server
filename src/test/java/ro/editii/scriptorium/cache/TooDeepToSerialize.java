package ro.editii.scriptorium.cache;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;

/** A value whose serialization fails as a deep DOM's does: a StackOverflowError (DiskCacheWriteFailureTest). */
public class TooDeepToSerialize implements Serializable {
    private void writeObject(ObjectOutputStream out) throws IOException {
        throw new StackOverflowError();
    }
}
