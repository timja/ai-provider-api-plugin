package io.jenkins.plugins.aiprovider.folder;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Plugin;
import hudson.model.Item;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.aiprovider.AiProvider;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Reads {@link AiFolderProperty} from folders. The Folders plugin is an optional dependency: call
 * {@link #available()} before anything else here.
 */
@Restricted(NoExternalUse.class)
public final class AiFolders {

    private AiFolders() {}

    /** Whether the Folders plugin is installed and active. */
    public static boolean available() {
        Jenkins j = Jenkins.getInstanceOrNull();
        if (j == null) {
            return false;
        }
        Plugin p = j.getPlugin("cloudbees-folder");
        return p != null && p.getWrapper().isActive();
    }

    /**
     * The AI settings of the folders around {@code item}, nearest first: {@code item} itself if it is a folder,
     * then the folders it is in.
     */
    @NonNull
    public static List<AiContext.Level> levels(@NonNull Item item) {
        List<AiContext.Level> out = new ArrayList<>();
        Object at = item instanceof AbstractFolder<?> ? item : item.getParent();
        while (at instanceof AbstractFolder<?> folder) {
            AiFolderProperty p = folder.getProperties().get(AiFolderProperty.class);
            if (p != null) {
                out.add(p.level(folder.getFullName()));
            }
            at = folder.getParent();
        }
        return out;
    }

    /** The full names of the folders that define providers, whether or not they may be used. */
    @NonNull
    public static List<String> foldersWithProviders() {
        List<String> out = new ArrayList<>();
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            for (AbstractFolder<?> folder : Jenkins.get().allItems(AbstractFolder.class)) {
                AiFolderProperty p = folder.getProperties().get(AiFolderProperty.class);
                if (p != null && !p.getProviders().isEmpty()) {
                    out.add(folder.getFullName());
                }
            }
        }
        return out;
    }

    /** Every provider that a folder defines and may use, for the View usage dialog. */
    @NonNull
    public static List<AiProvider> allFolderProviders() {
        List<AiProvider> out = new ArrayList<>();
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            for (AbstractFolder<?> folder : Jenkins.get().allItems(AbstractFolder.class)) {
                AiFolderProperty p = folder.getProperties().get(AiFolderProperty.class);
                if (p != null) {
                    out.addAll(p.level(folder.getFullName()).providers());
                }
            }
        }
        return out;
    }
}
