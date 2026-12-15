package com.vitalsoft.filestudio.models;

/**
 * What is needed to reopen a tab.
 *
 * @param kind   "page" or "module"
 * @param target page id or module id
 * @param folder the tab's own working folder, or empty
 */
public record TabState(String kind, String target, String folder, boolean selected) { }
