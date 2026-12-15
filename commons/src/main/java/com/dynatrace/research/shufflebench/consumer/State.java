package com.dynatrace.research.shufflebench.consumer;
import java.io.Serializable;

/**
 *  Keeps the state of a stateful consumer.
 */
public class State implements Serializable {
  private byte[] data;

  public State() {
  }

  public State(byte[] data) {
    this.data = data;
  }

  public byte[] getData() {
    return data;
  }

  public void setData(byte[] data) {
    this.data = data;
  }

}
