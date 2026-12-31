package io.jenkins.plugins.aiprovider;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Plugin;
import hudson.model.Item;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;

/**
 * Reads {@link AiFolderProperty} from folders. The Folders plugin is an optional dependency: call
 * {@link #available()} before anything else here.
 */
final class AiFolders {

    private AiFolders() {}

    /** Whether the Folders plugin is installed and active. */
    static boolean available() {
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
    static List<AiContext.Level> levels(@NonNull Item item) {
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

    /**
     * What a provider name stored before folders' providers went by their names with the folder in front meant: the
     * provider of that name of the nearest folder, from {@code at} outwards, that defines one, else the one under
     * Manage Jenkins › AI.
     *
     * @return the name with that folder in front, or {@code name} if no folder defines one or it has a folder in front
     */
    @CheckForNull
    static String legacyName(@CheckForNull String name, @NonNull Item at) {
        if (name == null || name.contains("/") || !available()) {
            return name;
        }
        List<String> folders = legacyAllowed(name, at);
        return folders.isEmpty() ? name : folders.get(0);
    }

    /**
     * The providers of that name that the folders from {@code at} outwards define, nearest first, with their folder
     * in front: what a name alone in a list of allowed providers allowed before.
     */
    @NonNull
    static List<String> legacyAllowed(@NonNull String name, @NonNull Item at) {
        List<String> out = new ArrayList<>();
        if (name.contains("/") || !available()) {
            return out;
        }
        Object folder = at instanceof AbstractFolder<?> ? at : at.getParent();
        while (folder instanceof AbstractFolder<?> f) {
            AiFolderProperty p = f.getProperties().get(AiFolderProperty.class);
            if (p != null && p.getProviders().stream().anyMatch(provider -> name.equals(provider.getName()))) {
                out.add(f.getFullName() + "/" + name);
            }
            folder = f.getParent();
        }
        return out;
    }

    /** The full names of the folders that define providers, whether or not they may be used. */
    @NonNull
    static List<String> foldersWithProviders() {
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
    static List<AiProvider> allFolderProviders() {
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
