package org.symphonykernel.core;

import java.util.Map;

import org.springframework.stereotype.Component;
import org.symphonykernel.Knowledge;
import org.symphonykernel.KnowledgeDescription;

/**
 * Interface for managing and retrieving knowledge descriptions and views.
 * Provides methods to fetch knowledge by name, retrieve view definitions, and
 * access active and all knowledge descriptions.
 */
@Component
public interface IknowledgeBase extends IDelta<KnowledgeDescription> {

    /**
        * Retrieves active or step-only knowledge; direct routing must check its status.
     *
     * @param name the name of the knowledge entity to retrieve
     * @return the knowledge entity
     */
    Knowledge GetByName(String name);    

    /**
     * Retrieves the view definition by its name.
     *
     * @param name the name of the view definition to retrieve
     * @return the view definition as a string
     */
    String GetViewDefByName(String name);

    /**
    * Retrieves all active knowledge descriptions across modules.
     *
     * @return a map of knowledge descriptions with their names as keys
     */
    default Map<String, String> getAllKnowledgeDescriptions() {
        return getActiveKnowledgeDescriptions();
    }
    
    /**
     * Retrieves the description for a specific knowledge entry.
     *
     * @param name the knowledge entry name
     * @return the description string
     */
    String getKnowledgeDescriptions(String name);

    /**
     * Retrieves active knowledge descriptions.
     *
     * @return a map of active knowledge descriptions with their names as keys
     */
    Map<String, String> getActiveKnowledgeDescriptions();

    /**
     * Retrieves all view descriptions.
     *
     * @return a map of view descriptions with their names as keys
     */
    Map<String, String> getAllVewDescriptions();
}
