/**
 * Represents an item in a flow with attributes such as name, payload, and prompts.
 * 
 * This class is used to define individual steps or items in a flow.
 * 
 * @author Cibin Jose
 */
package org.symphonykernel;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Represents a flow item with prompts and payload information.
 */
public class FlowItem {
   
    @JsonProperty("Name")
    String name;
    @JsonProperty("Key")
    String key;
    @JsonProperty("Payload")
    String payload;
    @JsonProperty("LoopKey")
    String loop;
    @JsonProperty("Array")
    boolean array;
    @JsonProperty("Order")
    Integer order;
    @JsonProperty("Condition")
    String condition;
    @JsonProperty("JSONPath")
    String jsonPath;    
    @JsonProperty("Required")    
    boolean required;
    /**
     * System-level prompt for the flow item.
     */
    @JsonProperty("SystemPrompt")
    public String SystemPrompt;

    @JsonProperty("UserPrompt")
    private String userPrompt;

    @JsonProperty("Timeout")
    private String timeout;

    @JsonProperty("MaxPromptChars")
    private JsonNode maxPromptChars;

    /** Returns the optional character budget for this agent's planning prompt. */
    public JsonNode getMaxPromptChars() {
        return maxPromptChars;
    }

    /** Returns the optional ISO-8601 execution timeout for this agent invocation. */
    public String getTimeout() {
        return timeout;
    }

    /** Returns the configured task for an agentic flow item. */
    public String getUserPrompt() {
        return userPrompt;
    }
    
    /**
     * Gets the name of the flow item.
     * 
     * @return the name
     */
    public String getName() {
        return name;
    }

    /**
     * Sets the name of the flow item.
     * 
     * @param name the name to set
     */
    public void setName(String name) {
        this.name = name;
    }
    /**
     * Gets the key of the flow item.
     * If the key is null or empty, the name is returned instead.
     *
     * @return the key or name
     */
    public String getKey() {
        return (key == null || key.isEmpty()) ? name : key;
    }

    /**
     * Sets the key of the flow item.
     *
     * @param key the key to set
     */
    public void setKey(String key) {
        this.key = key;
    }

    /**
     * Retrieves the payload of the flow item.
     *
     * @return the payload as a string
     */
    public String getPayload() {
        return payload;
    }

    /**
     * Sets the payload of the flow item.
     *
     * @param payload the payload to set
     */
    public void getPayload(String payload) {
        this.payload = payload;
    }

    /**
     * Checks if the flow item is an array.
     *
     * @return true if the flow item is an array, false otherwise
     */
    public boolean isArray() {
        return array;
    }
   
    /**
     * Sets whether the flow item is an array.
     *
     * @param a true if the flow item is an array, false otherwise
     */
    public void setArray(boolean a) {
        this.array = a;
    }

    /**
     * Checks if the flow item is required.
     *
     * @return true if required, false otherwise
     */
    public boolean isRequired() {
        return required;
    }
   
    /**
     * Sets whether the flow item is required.
     *
     * @param a true if required, false otherwise
     */
    public void setRequired(boolean a) {
        this.required = a;
    }
  
    /**
     * Gets the loop key of the flow item.
     *
     * @return the loop key
     */
    public String getLoopKey() {
        return loop;
    }

    /**
     * Sets the loop key of the flow item.
     *
     * @param a the loop key to set
     */
    public void setLoopKey(String a) {
        this.loop = a;
    }

    @Override
    public String toString() {
        return "FlowItem{" + "Name='" + name + '\'' + ", Paylod='" + payload + '\'' + '}';
    }

    /**
     * Retrieves the order of the flow item.
     *
     * @return the order as an Integer
     */
    public Integer getOrder() {
        return order;
    }

    /**
     * Sets the order of the flow item.
     *
     * @param order the order to set
     */
    public void setOrder(Integer order) {
        this.order = order;
    }

    /**
     * Retrieves the condition of the flow item.
     *
     * @return the condition as a String
     */
    public String getCondition() {
        return condition;
    }

    /**
     * Sets the condition of the flow item.
     *
     * @param condition the condition to set
     */
    public void setCondition(String condition) {
        this.condition = condition;
    }

    /** @return the JSON path expression */
    public String getJsonPath() {
        return jsonPath;
    }
    /**
     * Creates a shallow copy of this FlowItem.
     *
     * @return a new FlowItem with the same field values
     */
    public FlowItem copy() {
		FlowItem copy = new FlowItem();
		copy.name = this.name;
		copy.key = this.key;
		copy.payload = this.payload;
		copy.loop = this.loop;
		copy.array = this.array;
		copy.order = this.order;
		copy.condition = this.condition;
		copy.jsonPath = this.jsonPath;
		copy.required = this.required;
		copy.SystemPrompt = this.SystemPrompt;
        copy.userPrompt = this.userPrompt;
        copy.timeout = this.timeout;
        copy.maxPromptChars = this.maxPromptChars == null ? null : this.maxPromptChars.deepCopy();
		return copy;
	}
    
}
