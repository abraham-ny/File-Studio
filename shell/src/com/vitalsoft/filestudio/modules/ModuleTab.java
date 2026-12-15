package com.vitalsoft.filestudio.modules;

import com.vitalsoft.filestudio.tabs.ShellTab;

/** A tab belonging to a module, whether installed or still a placeholder. */
public interface ModuleTab extends ShellTab {
    /** The tab's working folder, or empty. */
    String folder();
}
