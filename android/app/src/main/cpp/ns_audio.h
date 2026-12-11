/* Nordstjernen — Android audio output for the engine's audio command stream. */

#ifndef NS_AUDIO_H
#define NS_AUDIO_H

typedef int (*ns_audio_feedback_fn)(void *renderer, const char *line);

void ns_audio_set_feedback(ns_audio_feedback_fn cb);
void ns_audio_command(void *page, void *renderer, const char *line);
void ns_audio_page_closed(void *page);

#endif
