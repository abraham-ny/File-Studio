package com.vitalsoft.filestudio.models;

import java.util.List;

/** One File Organizer category. */
public record Category(String name, String folder, List<String> extensions) { }
