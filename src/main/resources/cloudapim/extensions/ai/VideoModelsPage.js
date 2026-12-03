class VideoModelsPage extends Component {

  formSchema = {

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
    provider: {
      'type': 'select',
      props: {
        label: 'Provider', possibleValues: _.sortBy([
          {label: 'Luma', value: "luma"},
          {label: 'OpenRouter', value: "openrouter"}
        ], i => i.label)
      }
    },
    config: {
      type: "monaco-json",
      props: {
        label: 'Configuration',
        height: 300,
      }
    }
  };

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
    aiStudioColumn,
  ];

  formFlow = [
    'ai_studio_origin', '_loc', 'id', 'name', 'description', 'tags', 'metadata', '---', 'provider', 'config', '>>>Models restriction settings',
        'models.include',
        'models.exclude',
        'models.require_known_costs',];

  componentDidMount() {
    this.props.setTitle(`Video models`);
  }

  client = BackOfficeServices.apisClient('ai-gateway.extensions.cloud-apim.com', 'v1', 'video-models');

  render() {
    return (
      React.createElement(Table, {
        parentProps: this.props,
        selfUrl: "extensions/cloud-apim/ai-gateway/video-models",
        defaultTitle: "All Videos generation models",
        defaultValue: () => ({
          id: 'video-model_' + uuid(),
          name: 'Luma video generation models',
          description: 'A video generation model',
          tags: [],
          metadata: {},
          provider: 'luma',
          config: {
            connection: {
              token: 'xxxxxx',
              timeout: 180000
            },
            options: {
              model: 'ray-flash-2',
              aspect_ratio: '16:9',
              resolution: "720p",
              duration: "5s"
            }
          }
        }),
        onStateChange: (state, oldState, update) => {
          this.setState(state)
          if (!_.isEqual(state.provider, oldState.provider)) {
            console.log("set default value", state.provider)
            if (state.provider === 'luma') {
              update({
                id: state.id,
                name: state.name,
                description: state.description,
                tags: state.tags,
                metadata: state.metadata,
                provider: 'luma',
                config: {
                  connection: {
                    token: 'xxxxxx',
                    timeout: 180000
                  },
                  options: {
                    model: 'ray-flash-2',
                    aspect_ratio: '16:9',
                    resolution: "720p",
                    duration: "5s"
                  }
                },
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
                    token: 'xxxxxx',
                    timeout: 180000
                  },
                  options: {
                    enabled: true,
                    model: 'google/veo-3.1',
                    aspect_ratio: '16:9',
                    resolution: "720p",
                    duration: 8,
                    generate_audio: true,
                    poll_interval: 5000,
                    max_poll_attempts: 60
                  }
                },
              });
            }
          }
        },
        itemName: "Video model",
        // the targets of its connection and its pushed state, as for every type of model
        formSchema: { ...this.formSchema, ...modelTargetsFormSchema('video-models', 'video model') },
        formFlow: (state) => withModelTargetsFlow(this.formFlow, state, 'video-models'),
        columns: this.columns,
        stayAfterSave: true,
        fetchItems: (paginationState) => this.client.findAll(),
        updateItem: this.client.update,
        deleteItem: this.client.delete,
        createItem: this.client.create,
        navigateTo: (item) => {
          window.location = `/bo/dashboard/extensions/cloud-apim/ai-gateway/video-models/edit/${item.id}`
        },
        itemUrl: (item) => `/bo/dashboard/extensions/cloud-apim/ai-gateway/video-models/edit/${item.id}`,
        showActions: true,
        showLink: true,
        rowNavigation: true,
        extractKey: (item) => item.id,
        export: true,
        kubernetesKind: "ai-gateway.extensions.cloud-apim.com/VideoModel"
      }, null)
    );
  }
}