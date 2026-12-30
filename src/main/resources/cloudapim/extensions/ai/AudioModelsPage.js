class AudioModelsPage extends Component {
  state = {
    dynamicVoices: null
  }
  formSchema = (state) => ({
    ...aiStudioOriginField,
    _loc: {
      type: 'location',
      props: {},
    },
    id: {type: 'string', disabled: true, props: {label: 'Id', placeholder: '---'}},
    name: {
      type: 'string',
      props: {label: 'Name', placeholder: 'My Awesome Context'},
    },
    description: {
      type: 'string',
      props: {label: 'Description', placeholder: 'Description of the Context'},
    },
    metadata: {
      type: 'object',
      props: {label: 'Metadata'},
    },
    tags: {
      type: 'array',
      props: {label: 'Tags'},
    },
    provider: {
      'type': 'select',
      props: {
        label: 'Provider', possibleValues: _.sortBy([
          {label: 'OpenAI', value: "openai"},
          {label: 'Azure OpenAI', value: "azure-openai"},
          {label: 'Mistral', value: "mistral"},
          {label: 'Groq', value: "groq"},
          {label: 'ElevenLabs', value: "elevenlabs"},
          {label: 'Cloud Temple', value: "cloud-temple"},
          {label: 'AlphaEdge', value: "alphaedge"},
          {label: 'OpenRouter', value: "openrouter"},
          {label: 'OpenAI Compatible', value: "openai-compatible"},
          {label: 'OVH AI Endpoints (transcription)', value: "ovh-ai-endpoints"},
        ], i => i.label)
      }
    },
    'models.include': {
      type: 'array',
      props: { label: 'Include models', placeholder: 'model name', suffix: 'regex' },
    },
    'models.exclude': {
      type: 'array',
      props: { label: 'Exclude models', placeholder: 'model name', suffix: 'regex' },
    },
    'models.require_known_costs': {
      type: 'bool',
      props: {
        label: 'Require known costs',
        help: 'if enabled, a model the gateway cannot bill - no known price, or a price in a unit it cannot measure - is not listed and any call using it is rejected before reaching the provider',
      },
    },
    mode: {
      'type': 'select',
      props: {
        label: 'Mode', possibleValues: _.sortBy([
          // {label: 'Transcription', value: "transcription"},
          {label: 'Text to speech', value: "tts"},
        ], i => i.label)
      }
    },
    voice: ((state?.provider === 'openai' || state?.provider === 'azure-openai') ? {
      'type': 'select',
      props: {
        label: 'Voice', possibleValues: _.sortBy([
          {label: 'Alloy', value: "alloy"},
          {label: 'Sage', value: "sage"},
          {label: 'Ash', value: "Ash"},
          {label: 'Ballad', value: "ballad"},
          {label: 'Corad', value: "corad"},
          {label: 'Echo', value: "echo"},
          {label: 'Fable', value: "fable"},
          {label: 'Onyx', value: "onyx"},
          {label: 'Nova', value: "nova"},
        ], i => i.label)
      }
    } : state?.provider === 'groq' ? {
        'type': 'select',
        props: {
          label: 'Voice', possibleValues: _.sortBy([
            {label: 'Arista-PlayAI', value: "arista-PlayAI"},
            {label: 'Atlas-PlayAI', value: "Atlas-PlayAI"},
            {label: 'Basil-PlayAI', value: "Basil-PlayAI"},
            {label: 'Briggs-PlayAI,', value: "Briggs-PlayAI,"},
          ], i => i.label)
        }
      } :
      state?.provider === 'elevenlab' ?
        {
          'type': 'select',
          props: {
            label: 'Voice', possibleValues: _.sortBy([
              {label: 'Aria', value: "9BWtsMINqrJLrRacOk9x"},
              {label: 'Roger', value: "CwhRBWXzGAHq8TQ4Fs17"},
            ], i => i.label)
          }
        } :
        {
          'type': 'select',
          props: {
            label: 'Voice', possibleValues: _.sortBy([
              {label: 'Alloy', value: "alloy"},
            ], i => i.label)
          }
        }),
    config: {
      type: "monaco-json",
      props: {
        label: 'Configuration',
        height: 300,
      }
    }
  });


  fetchVoices = (audioModel, force) => {
    console.log("got provider from  fetchVoices  = ", audioModel)
    fetch(`/extensions/cloud-apim/extensions/ai-extension/audio-models/_voices`, {
      method: 'POST',
      credentials: 'include',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify(audioModel)
    }).then(r => {
      if (r.status === 200) {
        r.json().then(body => {
          if (body.done) {
            console.log("fetching new Voices...", body.voices)
            this.setState({ dynamicVoices: body.voices })
          }
        })
      }
    })
  }

  columns = [
    {
      title: 'Name',
      filterId: 'name',
      content: (item) => item.name,
    },
    {
      title: 'Description',
      filterId: 'description',
      content: (item) => item.description,
    },
    {
      title: 'Provider',
      filterId: 'provider',
      content: (item) => item.provider,
    },
    aiStudioColumn,
  ];


  formFlow = (state) => {
    if (!state.provider) {
      return [
        'ai_studio_origin', '_loc', 'id', 'name', 'description', 'tags', 'metadata', '---', 'provider']
    }
    return [
      'ai_studio_origin', '_loc', 'id', 'name', 'description', 'tags', 'metadata', '---', 'provider', 'config', '>>>Models restriction settings',
        'models.include',
        'models.exclude',
        'models.require_known_costs',]
  };

  componentDidMount() {
    this.props.setTitle(`Audio models`);
  }

  client = BackOfficeServices.apisClient('ai-gateway.extensions.cloud-apim.com', 'v1', 'audio-models');

  render() {
    const formSchemaBuilder = this.formSchema(this.state || {});
    return (
      React.createElement(Table, {
        parentProps: this.props,
        selfUrl: "extensions/cloud-apim/ai-gateway/audio-models",
        defaultTitle: "All Audio models",
        defaultValue: () => ({
          id: 'audio-model_' + uuid(),
          name: 'Audio model',
          description: 'An audio model',
          tags: [],
          metadata: {},
          config: {}
        }),
        onStateChange: (state, oldState, _update) => {
          // another kind of provider starts from its own defaults, in the same organization
          const update = (item) => _update({ _loc: state._loc, ...item });
          this.setState(state)

          if (!_.isEqual(state.provider, oldState.provider)) {
            console.log("set default value", state.provider);

            this.fetchVoices(state, false);

            if (state.provider === 'openai' || state.provider === 'azure-openai' || state.provider === 'cloud-temple') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: state.provider,
                config: {
                  connection: {
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    tts: {
                      enabled: true,
                      model: 'gpt-4o-mini-tts',
                      response_format: 'mp3',
                      speed: 1
                    },
                    stt: {
                      enabled: true,
                      model: 'gpt-4o-mini-transcribe',
                    },
                    translation: {
                      enabled: true,
                      model: 'whisper-1'
                    }
                  }
                }
              });
            } else if (state.provider === 'groq') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'groq',
                config: {
                  connection: {
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    tts: {
                      enabled: true,
                      model: 'playai-tts',
                      response_format: 'wav'
                    },
                    stt: {
                      enabled: true,
                      model: 'whisper-large-v3-turbo',
                    },
                    translation: {
                      enabled: true,
                      model: 'whisper-large-v3'
                    }
                  }
                }
              });
            } else if (state.provider === 'elevenlabs') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'elevenlabs',
                config: {
                  connection: {
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    tts: {
                      enabled: true,
                      model_id: 'eleven_multilingual_v2',
                      output_format: 'mp3_44100_128'
                    },
                    stt: {
                      enabled: true,
                    }
                  }
                }
              });
            } else if (state.provider === 'mistral') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'mistral',
                config: {
                  connection: {
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    stt: {
                      enabled: true,
                      model: 'voxtral-mini-latest',
                      diarize: false,
                      temperature: 0.0,
                      language: 'english',
                    }
                  }
                }
              });
            } else if (state.provider === 'alphaedge') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'alphaedge',
                config: {
                  connection: {
                    base_url: 'https://api-endpoints.alphaedge-ai.com',
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    stt: {
                      enabled: true,
                      model: 'alpha-audio-v1',
                      enable_diarization: false,
                      enable_postcorrect: false,
                    }
                  }
                }
              });
            } else if (state.provider === 'openrouter') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'openrouter',
                config: {
                  connection: {
                    base_url: 'https://openrouter.ai/api/v1',
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    tts: {
                      enabled: true,
                      model: 'elevenlabs/eleven-turbo-v2',
                      voice: 'alloy',
                      response_format: 'mp3',
                      speed: 1,
                    },
                    stt: {
                      enabled: true,
                      model: 'openai/whisper-large-v3',
                      language: 'en',
                      temperature: 0.0,
                    }
                  }
                }
              });
            } else if (state.provider === 'openai-compatible') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'openai-compatible',
                config: {
                  connection: {
                    base_url: '',
                    provider_name: 'OpenAI Compatible',
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    tts: {
                      enabled: true,
                      model: 'gpt-4o-mini-tts',
                      response_format: 'mp3',
                      speed: 1
                    },
                    stt: {
                      enabled: true,
                      model: 'gpt-4o-mini-transcribe',
                    },
                    translation: {
                      enabled: true,
                      model: 'whisper-1'
                    }
                  }
                }
              });
            } else if (state.provider === 'ovh-ai-endpoints') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'ovh-ai-endpoints',
                config: {
                  connection: {
                    base_url: BaseUrls.ovhUnified,
                    token: 'xxxxx',
                    timeout: 180000,
                  },
                  options: {
                    // OVH AI Endpoints supports transcription (speech-to-text) only
                    stt: {
                      enabled: true,
                      model: 'your-transcription-model',
                    }
                  }
                }
              });
            }

          }
        },
        itemName: "Audio model",
        // the targets of its connection and its pushed state, as for every type of model
        formSchema: { ...formSchemaBuilder, ...modelTargetsFormSchema('audio-models', 'audio model') },
        formFlow: (state) => withModelTargetsFlow(this.formFlow(state), state, 'audio-models'),
        columns: this.columns,
        stayAfterSave: true,
        fetchItems: (paginationState) => this.client.findAll(),
        updateItem: this.client.update,
        deleteItem: this.client.delete,
        createItem: this.client.create,
        navigateTo: (item) => {
          window.location = `/bo/dashboard/extensions/cloud-apim/ai-gateway/audio-models/edit/${item.id}`
        },
        itemUrl: (item) => `/bo/dashboard/extensions/cloud-apim/ai-gateway/audio-models/edit/${item.id}`,
        showActions: true,
        showLink: true,
        rowNavigation: true,
        extractKey: (item) => item.id,
        export: true,
        kubernetesKind: "ai-gateway.extensions.cloud-apim.com/AudioModel"
      }, null)
    );
  }
}
